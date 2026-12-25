package com.seonmap;

import com.seonmap.net.Acceptor;
import com.seonmap.store.Bytes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 연결 스레드, 대기열, 연결 종료. */
class ConnectionTest {

    private static final Duration LIMIT = Duration.ofSeconds(8);

    private SeonMapServer server;

    @BeforeEach
    void start() throws IOException {
        server = SeonMapServer.start(SeonMapConfig.memory(0));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    @DisplayName("앱의 가상 스레드가 캐리어를 모두 붙잡고 있어도 응답한다")
    void busyCarriers() throws Exception {
        int carriers = Runtime.getRuntime().availableProcessors();
        CountDownLatch busy = new CountDownLatch(carriers);
        AtomicBoolean stop = new AtomicBoolean();
        try {
            for (int i = 0; i < carriers; i++) {
                Thread.ofVirtual().start(() -> {
                    busy.countDown();
                    while (!stop.get()) {
                        Thread.onSpinWait();
                    }
                });
            }
            assertTrue(busy.await(5, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                try (RawClient client = new RawClient(server.port())) {
                    assertEquals("PONG", client.call("PING"));
                }
            });
        } finally {
            stop.set(true);
        }
    }

    @Test
    @DisplayName("응답을 읽지 않고 많이 보내도 멈추지 않고 순서대로 응답한다")
    void largePipeline() {
        String big = "x".repeat(1024);
        assertTimeoutPreemptively(LIMIT, () -> {
            try (RawClient client = new RawClient(server.port())) {
                client.call("SET", "big", big);
                client.call("RPUSH", "list", "a", "b");
                ByteArrayOutputStream commands = new ByteArrayOutputStream();
                for (int i = 0; i < 50_000; i++) {
                    RawClient.encode(commands, "GET", "big");
                    switch (i % 4) {
                        case 0 -> RawClient.encode(commands, "INCR", "n");
                        case 1 -> RawClient.encode(commands, "ECHO", "echo" + i);
                        case 2 -> RawClient.encode(commands, "LRANGE", "list", "0", "-1");
                        default -> RawClient.encode(commands, "NOPE");
                    }
                }
                client.sendRaw(commands.toByteArray());
                for (int i = 0; i < 50_000; i++) {
                    assertEquals(big, client.read());
                    Object reply = client.read();
                    switch (i % 4) {
                        case 0 -> assertEquals(i / 4 + 1L, reply);
                        case 1 -> assertEquals("echo" + i, reply);
                        case 2 -> assertEquals(List.of("a", "b"), reply);
                        default -> assertTrue(((String) reply).startsWith("-ERR unknown command"));
                    }
                }
                assertEquals("PONG", client.call("PING"));
            }
        });
    }

    private Set<?> sessions() throws Exception {
        return (Set<?>) FailureTest.read(FailureTest.read(server, "acceptor"), "sessions");
    }

    /** 하나뿐인 연결의 대기열 크기. */
    private AtomicLong pending() throws Exception {
        return (AtomicLong) FailureTest.read(sessions().iterator().next(), "pending");
    }

    private long totalPending() throws Exception {
        long total = 0;
        for (Object session : sessions()) {
            total += ((AtomicLong) FailureTest.read(session, "pending")).get();
        }
        return total;
    }

    private static byte[] repeat(int count, String... command) throws IOException {
        ByteArrayOutputStream commands = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            RawClient.encode(commands, command);
        }
        return commands.toByteArray();
    }

    @Test
    @DisplayName("응답을 읽지 않고 큰 값을 힙보다 많이 요청해도 다른 연결은 정상이고, 읽기 시작하면 모두 받는다")
    void pausesWhenRepliesPileUp() {
        int size = 1024 * 1024;
        long heap = Runtime.getRuntime().maxMemory();
        int calls = (int) (heap / size * 5 / 4);
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            try (RawClient client = new RawClient(server.port())) {
                client.call("SET", "big", "x".repeat(size));
                AtomicLong pending = pending();
                client.sendRaw(repeat(calls, "GETRANGE", "big", "0", "-1")); // 부를 때마다 값을 복사한다
                FailureTest.await(() -> pending.get() > heap / 4);
                try (RawClient other = new RawClient(server.port())) {
                    for (int i = 0; i < 100; i++) {
                        assertEquals((long) i + 1, other.call("INCR", "n"));
                    }
                }
                assertTrue(pending.get() < heap / 4 + 2 * size, "pending=" + pending);
                client.skip((long) calls * (("$" + size + "\r\n").length() + size + 2));
                assertEquals("PONG", client.call("PING"));
            }
        });
    }

    @Test
    @DisplayName("응답을 읽지 않는 연결이 여러 개여도 합쳐서 한도까지만 쌓고 다른 연결은 정상이다")
    void limitsRepliesOfAllConnections() {
        int size = 100 * 1024;
        long heap = Runtime.getRuntime().maxMemory();
        assertTimeoutPreemptively(LIMIT, () -> {
            byte[] commands = repeat((int) (heap / size * 5 / 4 / 4), "GETRANGE", "big", "0", "-1");
            List<RawClient> stuck = new ArrayList<>();
            try (RawClient other = new RawClient(server.port())) {
                other.call("SET", "big", "x".repeat(size));
                for (int i = 0; i < 4; i++) {
                    RawClient client = new RawClient(server.port());
                    stuck.add(client);
                    client.sendRaw(commands);
                }
                FailureTest.await(() -> totalPending() > heap / 4);
                Thread.sleep(100); // 한도가 없으면 그사이 계속 늘어난다
                for (int i = 0; i < 100; i++) {
                    assertEquals("PONG", other.call("PING"));
                }
                other.sendRaw(repeat(100, "INCR", "n"));
                for (int i = 0; i < 100; i++) {
                    assertEquals(i + 1L, other.read());
                }
                long total = totalPending();
                assertTrue(total < heap / 4 + 4 * (1024 * 1024 + 2 * size), "total=" + total);
            } finally {
                for (RawClient client : stuck) {
                    client.close();
                }
            }
        });
    }

    /** 서버가 더 읽지 않으면 보내는 쪽도 멈추므로 따로 보낸다. */
    private static void sendInBackground(RawClient client, byte[] commands) {
        Thread.ofPlatform().daemon().start(() -> {
            try {
                client.sendRaw(commands);
            } catch (IOException ignored) {
                // 테스트가 끝나 연결을 닫았다
            }
        });
    }

    @Test
    @DisplayName("INFO 처럼 문자열로 만든 응답도 크기로 세어 한도에서 멈추고 다른 연결은 정상이다")
    void limitsTextReplies() {
        long heap = Runtime.getRuntime().maxMemory();
        assertTimeoutPreemptively(LIMIT, () -> {
            try (RawClient client = new RawClient(server.port())) {
                int size = ((String) client.call("INFO")).length();
                AtomicLong pending = pending();
                sendInBackground(client, repeat((int) (heap / 2 / size), "INFO"));
                FailureTest.await(() -> pending.get() > heap / 4);
                Thread.sleep(100); // 한도가 없으면 그사이 계속 늘어난다
                assertTrue(pending.get() < heap / 4 + 1024 * 1024, "pending=" + pending);
                try (RawClient other = new RawClient(server.port())) {
                    assertEquals("PONG", other.call("PING"));
                }
            }
        });
    }

    @Test
    @DisplayName("인증하지 않은 연결은 응답을 읽지 않고 많이 보내도 서버에 쌓이지 않고, 읽으면 모두 받는다")
    void queuesNothingBeforeAuth() {
        int calls = 100_000;
        assertTimeoutPreemptively(LIMIT, () -> {
            try (SeonMapServer locked = SeonMapServer.start(SeonMapConfig.memory(0).withPassword("pw"));
                 RawClient client = new RawClient(locked.port())) {
                String denied = (String) client.call("GET", "k");
                assertTrue(denied.startsWith("-NOAUTH"), denied);
                Object acceptor = FailureTest.read(locked, "acceptor");
                AtomicLong queued = (AtomicLong) FailureTest.read(acceptor, "queued");
                sendInBackground(client, repeat(calls, "GET", "k"));
                for (int i = 0; i < 20; i++) {
                    Thread.sleep(10);
                    assertEquals(0, queued.get());
                }
                client.skip((long) calls * (denied.length() + 2));
                assertEquals("OK", client.call("AUTH", "pw"));
                assertEquals(0, queued.get());
            }
        });
    }

    /** 한도를 거의 채운 채 30초 넘게 읽지 않은 것으로 보이는 연결. 서버의 첫 연결이어야 한다. */
    private RawClient stalled(int size, int calls) throws Exception {
        RawClient client = new RawClient(server.port());
        client.call("SET", "big", "x".repeat(size));
        AtomicLong pending = pending();
        client.sendRaw(repeat(calls, "GETRANGE", "big", "0", "-1"));
        FailureTest.await(() -> pending.get() > (calls - 16L) * size); // 일부는 소켓 버퍼로 빠진다
        Thread.sleep(200); // 소켓 버퍼가 차서 전송이 멈출 때까지
        write("lastSent", System.nanoTime() - Duration.ofSeconds(31).toNanos());
        return client;
    }

    /** 하나뿐인 연결의 값을 바꾼다. */
    private void write(String name, long value) throws Exception {
        Object session = sessions().iterator().next();
        Field field = session.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.setLong(session, value);
    }

    @Test
    @DisplayName("한도를 넘으면 자리를 붙들고 읽지 않는 연결을 끊고, 기다리던 연결은 이어서 처리한다")
    void closesStalledConnection() {
        int size = 1_000_000;
        int calls = (int) (Runtime.getRuntime().maxMemory() / 4 / size) - 8;
        String value = "x".repeat(1024);
        assertTimeoutPreemptively(LIMIT, () -> {
            try (RawClient stalled = stalled(size, calls);
                 RawClient other = new RawClient(server.port())) {
                byte[] commands = repeat(100, "ECHO", value);
                for (int i = 0; i < 400; i++) { // 다 보낸 뒤에 읽는다. 요청도 커서 소켓 버퍼에 들어가지 않는다
                    other.sendRaw(commands);
                }
                for (int i = 0; i < 40_000; i++) {
                    assertEquals(value, other.read());
                }
                assertEquals("PONG", other.call("PING"));
                assertThrows(IOException.class, () -> stalled.skip((long) calls * size));
            }
        });
    }

    @Test
    @DisplayName("한도를 넘지 않았으면 오래 읽지 않은 연결도 끊지 않는다")
    void keepsStalledConnectionUnderLimit() {
        int size = 1_000_000;
        int calls = (int) (Runtime.getRuntime().maxMemory() / 4 / size) - 8;
        assertTimeoutPreemptively(LIMIT, () -> {
            try (RawClient stalled = stalled(size, calls)) {
                ((Acceptor) FailureTest.read(server, "acceptor")).closeStalled();
                stalled.skip((long) calls * (("$" + size + "\r\n").length() + size + 2));
                assertEquals("PONG", stalled.call("PING"));
            }
        });
    }

    @Test
    @DisplayName("큰 응답 하나를 보내는 중에도 상대가 읽고 있으면 보낸 시각을 갱신한다")
    void tracksProgressWithinReply() {
        int size = 32 * 1024 * 1024;
        assertTimeoutPreemptively(LIMIT, () -> {
            try (RawClient client = new RawClient(server.port())) {
                client.call("SET", "big", "x".repeat(size));
                AtomicLong pending = pending();
                Object session = sessions().iterator().next();
                client.sendRaw(repeat(2, "GET", "big"));
                FailureTest.await(() -> pending.get() > 2L * size);
                Thread.sleep(200); // 소켓 버퍼가 차서 전송이 멈출 때까지
                long queued = pending.get();
                Object sent = FailureTest.read(session, "lastSent");
                int part = size / 4;
                client.skip(part);
                FailureTest.await(() -> !sent.equals(FailureTest.read(session, "lastSent")));
                assertEquals(queued, pending.get()); // 아직 첫 응답을 보내는 중이다
                client.skip(2L * (("$" + size + "\r\n").length() + size + 2) - part);
                assertEquals("PONG", client.call("PING"));
            }
        });
    }

    @Test
    @DisplayName("연결을 끝낼 때 기다리는 한도보다 오래 걸려도 상대가 읽고 있으면 모두 보낸다")
    void finishesSlowReader() {
        int size = 1_000_000;
        int calls = 40;
        assertTimeoutPreemptively(LIMIT, () -> {
            try (RawClient client = new RawClient(server.port())) {
                client.call("SET", "big", "x".repeat(size));
                write("finishLimit", Duration.ofMillis(500).toNanos());
                ByteArrayOutputStream commands = new ByteArrayOutputStream();
                commands.write(repeat(calls, "GET", "big"));
                RawClient.encode(commands, "QUIT");
                client.sendRaw(commands.toByteArray());
                for (int i = 0; i < calls; i++) {
                    Thread.sleep(50);
                    client.skip(("$" + size + "\r\n").length() + size + 2);
                }
                assertEquals("OK", client.read());
            }
        });
    }

    @Test
    @DisplayName("연결을 끝낼 때 상대가 아무것도 읽지 않으면 한도까지만 기다리고 끊는다")
    void finishGivesUpOnStalledReader() {
        assertTimeoutPreemptively(LIMIT, () -> {
            try (RawClient client = new RawClient(server.port())) {
                client.call("SET", "big", "x".repeat(1_000_000));
                write("finishLimit", Duration.ofMillis(500).toNanos());
                client.sendRaw(repeat(40, "GET", "big"));
                client.finishSending();
                FailureTest.await(() -> sessions().isEmpty());
            }
        });
    }

    @Test
    @DisplayName("응답이나 구독 메시지를 남긴 채 끊겨도 합계에서 빠진다")
    void releasesQueuedOnDisconnect() {
        String message = "x".repeat(1024 * 1024);
        assertTimeoutPreemptively(LIMIT, () -> {
            AtomicLong queued = (AtomicLong) FailureTest.read(FailureTest.read(server, "acceptor"), "queued");
            try (RawClient other = new RawClient(server.port())) {
                other.call("SET", "big", message);
                try (RawClient reader = new RawClient(server.port());
                     RawClient subscriber = new RawClient(server.port())) {
                    subscriber.call("SUBSCRIBE", "news");
                    for (int i = 0; i < 25; i++) {
                        other.call("PUBLISH", "news", message);
                    }
                    FailureTest.await(() -> queued.get() > 15L * message.length());
                    reader.sendRaw(repeat(50, "GETRANGE", "big", "0", "-1"));
                    FailureTest.await(() -> queued.get() > 55L * message.length());
                }
                FailureTest.await(() -> queued.get() == 0);

                try (RawClient slow = new RawClient(server.port())) {
                    slow.call("SUBSCRIBE", "news");
                    while (!other.call("PUBLISH", "news", message).equals(0L)) {
                        // 밀린 메시지가 한도를 넘어 서버가 끊을 때까지
                    }
                    FailureTest.await(() -> queued.get() == 0);
                }
                other.sendRaw(repeat(100, "GET", "big"));
                other.skip(100L * (("$" + message.length() + "\r\n").length() + message.length() + 2));
                FailureTest.await(() -> queued.get() == 0);
            }
        });
    }

    @Test
    @DisplayName("응답이 많이 밀려 있어도 구독 메시지 때문에 끊지 않는다")
    void repliesDoNotCountAsMessages() {
        String big = "x".repeat(16 * 1024 * 1024); // 소켓 버퍼에 다 들어가지 않아 뒤의 응답이 밀린다
        int calls = 600;
        String[] missing = new String[1001];
        Arrays.fill(missing, "none");
        missing[0] = "MGET";
        assertTimeoutPreemptively(LIMIT, () -> {
            try (RawClient subscriber = new RawClient(server.port())) {
                subscriber.call("SET", "big", big);
                AtomicLong pending = pending();
                subscriber.call("SUBSCRIBE", "news");
                ByteArrayOutputStream commands = new ByteArrayOutputStream();
                RawClient.encode(commands, "GET", "big");
                for (int i = 0; i < calls; i++) {
                    RawClient.encode(commands, missing);
                }
                subscriber.sendRaw(commands.toByteArray());
                FailureTest.await(() -> pending.get() > 36L * 1024 * 1024);
                try (RawClient publisher = new RawClient(server.port())) {
                    assertEquals(1L, publisher.call("PUBLISH", "news", "first"));
                    assertEquals(1L, publisher.call("PUBLISH", "news", "second"));
                }
                assertEquals(big, subscriber.read());
                List<Object> messages = new ArrayList<>();
                for (int i = 0; i < calls + 2; i++) { // 메시지는 응답 사이 어디에나 낄 수 있다
                    List<?> reply = (List<?>) subscriber.read();
                    if (reply.getFirst() != null) {
                        messages.add(reply);
                    }
                }
                assertEquals(List.of(List.of("message", "news", "first"), List.of("message", "news", "second")), messages);
            }
        });
    }

    private interface Ending {
        void send(RawClient client, ByteArrayOutputStream commands) throws IOException;
    }

    /** 쌓인 응답을 모두 받은 다음의 클라이언트로 이어서 확인한다. */
    private RawClient endAfterReplies(boolean subscribed, Ending ending) throws IOException {
        String big = "x".repeat(100_000);
        RawClient client = new RawClient(server.port());
        client.call("SET", "big", big);
        if (subscribed) {
            client.call("SUBSCRIBE", "news");
        }
        ByteArrayOutputStream commands = new ByteArrayOutputStream();
        for (int i = 0; i < 100; i++) {
            RawClient.encode(commands, "GET", "big");
        }
        ending.send(client, commands);
        for (int i = 0; i < 100; i++) {
            assertEquals(big, client.read());
        }
        return client;
    }

    @Test
    @DisplayName("연결을 끝내기 전에 쌓인 응답을 모두 보낸다")
    void sendsRepliesBeforeClosing() {
        assertTimeoutPreemptively(LIMIT, () -> {
            for (boolean subscribed : new boolean[]{false, true}) {
                try (RawClient client = endAfterReplies(subscribed, (c, commands) -> {
                    RawClient.encode(commands, "QUIT");
                    c.sendRaw(commands.toByteArray());
                })) {
                    assertEquals("OK", client.read());
                    assertThrows(IOException.class, client::read);
                }
                try (RawClient client = endAfterReplies(subscribed, (c, commands) -> {
                    c.sendRaw(commands.toByteArray());
                    c.finishSending();
                })) {
                    assertThrows(IOException.class, client::read);
                }
                try (RawClient client = endAfterReplies(subscribed, (c, commands) -> {
                    commands.write(Bytes.of("*1\r\n$4\r\nPI").array()); // 마지막 명령이 잘린 채 끝난다
                    c.sendRaw(commands.toByteArray());
                    c.finishSending();
                })) {
                    assertThrows(IOException.class, client::read);
                }
                try (RawClient client = endAfterReplies(subscribed, (c, commands) -> {
                    commands.write('x');
                    c.sendRaw(commands.toByteArray());
                })) {
                    assertTrue(((String) client.read()).startsWith("-ERR Protocol error"));
                    assertThrows(IOException.class, client::read);
                }
            }
        });
    }

    @Test
    @DisplayName("구독 메시지를 읽지 않는 연결만 끊기고 나머지는 모두 받는다")
    void slowSubscriber() {
        String message = "x".repeat(1024 * 1024);
        assertTimeoutPreemptively(LIMIT, () -> {
            try (RawClient publisher = new RawClient(server.port());
                 RawClient reading = new RawClient(server.port());
                 RawClient stuck = new RawClient(server.port())) {
                reading.call("SUBSCRIBE", "news");
                stuck.call("SUBSCRIBE", "news");
                assertEquals(2L, publisher.call("PUBLISH", "news", message));
                assertEquals(List.of("message", "news", message), reading.read());
                Object receivers = 2L;
                for (int i = 0; i < 60; i++) {
                    receivers = publisher.call("PUBLISH", "news", message);
                    assertEquals(List.of("message", "news", message), reading.read());
                }
                assertEquals(1L, receivers);
                assertThrows(IOException.class, () -> {
                    while (true) {
                        stuck.read();
                    }
                });
            }
        });
    }

    @Test
    @DisplayName("작은 구독 메시지는 많이 밀려도 끊지 않는다")
    void manySmallMessages() {
        String padding = "x".repeat(500);
        int count = 20_000;
        assertTimeoutPreemptively(LIMIT, () -> {
            try (RawClient publisher = new RawClient(server.port());
                 RawClient subscriber = new RawClient(server.port())) {
                subscriber.call("SUBSCRIBE", "news");
                ByteArrayOutputStream commands = new ByteArrayOutputStream();
                for (int i = 0; i < count; i++) {
                    RawClient.encode(commands, "PUBLISH", "news", i + padding);
                }
                publisher.sendRaw(commands.toByteArray());
                for (int i = 0; i < count; i++) {
                    assertEquals(1L, publisher.read());
                }
                for (int i = 0; i < count; i++) {
                    assertEquals(List.of("message", "news", i + padding), subscriber.read());
                }
            }
        });
    }
}
