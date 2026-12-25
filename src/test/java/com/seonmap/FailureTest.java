package com.seonmap;

import com.seonmap.engine.Client;
import com.seonmap.engine.Engine;
import com.seonmap.engine.Reply;
import com.seonmap.persist.AppendLog;
import com.seonmap.store.Bytes;
import com.seonmap.store.Database;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.Closeable;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 디스크나 메모리가 부족할 때. 정리 시점을 직접 정하려고 대부분 서버 없이 엔진만 띄운다. */
class FailureTest {

    @TempDir
    Path dir;

    private final Client client = new Client(1) {
        {
            authenticated = true;
        }

        @Override
        protected void push(Object message) {
            // 구독하지 않는다
        }
    };

    /** 켜 둔 동안 이 키를 건드리는 첫 명령이 메모리 부족으로 실패한다. */
    private static final class Trap extends HashSet<Client> {
        private final AtomicBoolean armed = new AtomicBoolean();

        @Override
        public void forEach(Consumer<? super Client> action) {
            if (armed.compareAndSet(true, false)) {
                throw new OutOfMemoryError("test");
            }
        }
    }

    private Path file() {
        return dir.resolve("test.aof");
    }

    private Engine open() throws Exception {
        Engine engine = new Engine(null);
        engine.open(file());
        return engine;
    }

    private Object call(Engine engine, String... args) {
        Object reply = engine.execute(client, Arrays.stream(args).map(Bytes::of).toArray(Bytes[]::new));
        return reply instanceof Bytes value ? value.toString() : reply;
    }

    private static void assertRejected(Object reply) {
        assertTrue(assertInstanceOf(Reply.Failure.class, reply).message().startsWith("MISCONF"), reply.toString());
    }

    static Object read(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static Trap trap(Engine engine, String key) throws Exception {
        Trap trap = new Trap();
        ((Database[]) read(engine, "databases"))[0].watchers.put(Bytes.of(key), trap);
        return trap;
    }

    static void await(Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.call()) {
            assertTrue(System.nanoTime() - deadline < 0, "시간 안에 조건이 맞지 않았습니다");
            Thread.sleep(10);
        }
    }

    @Test
    @DisplayName("파일에 쓰지 못해도 읽기는 만료된 키를 지우고 정상 응답하고, 쓰기만 거부한다")
    void readsSurviveWriteFailure() throws Exception {
        try (Engine engine = open()) {
            call(engine, "SET", "a", "1", "PX", "1");
            call(engine, "SET", "b", "1", "PX", "1");
            call(engine, "SET", "c", "1");
            Thread.sleep(5);
            ((Closeable) read(read(engine, "log"), "out")).close();
            assertNull(call(engine, "GET", "a")); // 여기서 처음 실패한다
            assertNull(call(engine, "GET", "b"));
            assertEquals("1", call(engine, "GET", "c"));
            assertRejected(call(engine, "SET", "c", "2"));
            engine.maintain();
            assertEquals(Reply.OK, call(engine, "SET", "c", "3"));
        }
        try (Engine engine = open()) {
            assertEquals("3", call(engine, "GET", "c"));
        }
    }

    @Test
    @DisplayName("묶음 안의 쓰기를 기록하지 못하면 EXEC 가 실패를 알린다")
    void transactionReportsWriteFailure() throws Exception {
        try (Engine engine = open()) {
            call(engine, "MULTI");
            call(engine, "SET", "a", "1");
            call(engine, "GET", "a");
            ((Closeable) read(read(engine, "log"), "out")).close();
            assertRejected(call(engine, "EXEC"));
        }
    }

    @Test
    @DisplayName("쓰기 도중 메모리가 부족하면 파일을 다시 써서 값과 맞출 때까지 쓰기를 거부한다")
    void outOfMemoryDuringWrite() throws Exception {
        try (Engine engine = open()) {
            Trap trap = trap(engine, "b");
            call(engine, "MULTI");
            call(engine, "SET", "a", "1");
            call(engine, "SET", "b", "1");
            trap.armed.set(true);
            assertThrows(OutOfMemoryError.class, () -> call(engine, "EXEC"));
            assertEquals("1", call(engine, "GET", "b"));
            assertRejected(call(engine, "SET", "c", "1"));
            engine.maintain();
            assertEquals(Reply.OK, call(engine, "SET", "c", "1"));
        }
        try (Engine engine = open()) {
            assertEquals(3L, call(engine, "DBSIZE"));
        }
    }

    @Test
    @DisplayName("닫을 때 다시 쓰기가 예외로 끝나도 파일 잠금은 풀린다")
    void closeReleasesLock() throws Exception {
        Engine engine = open();
        call(engine, "SET", "a", "1");
        ((Database[]) read(engine, "databases"))[0].entries
                .put(Bytes.of("bad"), new Database.Entry("지원하지 않는 종류"));
        ((AppendLog) read(engine, "log")).invalidate();
        assertThrows(IllegalStateException.class, engine::close);
        try (Engine again = open()) {
            assertEquals("1", call(again, "GET", "a"));
        }
    }

    @Test
    @DisplayName("파일을 복구하다 메모리가 부족해도 잠금이 풀려 다시 열 수 있다")
    void failedOpenReleasesLock() throws Exception {
        try (Engine engine = open()) {
            call(engine, "SET", "a", "1");
        }
        Engine failing = new Engine(null);
        trap(failing, "a").armed.set(true);
        assertThrows(OutOfMemoryError.class, () -> failing.open(file()));
        try (Engine engine = open()) {
            assertEquals("1", call(engine, "GET", "a"));
        }
    }

    @Test
    @DisplayName("켜다가 메모리가 부족해도 포트가 풀려 다시 켤 수 있다")
    void failedStartReleasesPort() throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        Path failing = (Path) Proxy.newProxyInstance(Path.class.getClassLoader(), new Class<?>[]{Path.class},
                (proxy, method, args) -> {
                    throw new OutOfMemoryError("test");
                });
        SeonMapConfig config = SeonMapConfig.memory(port);
        assertThrows(OutOfMemoryError.class, () -> SeonMapServer.start(config.withFile(failing)));
        SeonMapServer.start(config).close();
    }

    @Test
    @DisplayName("정리 작업이 메모리 부족으로 한 번 실패해도 다음 정리는 계속된다")
    void maintenanceSurvivesError() throws Exception {
        try (SeonMapServer server = SeonMapServer.start(SeonMapConfig.memory(0));
             RawClient c = new RawClient(server.port())) {
            Trap trap = trap((Engine) read(server, "engine"), "trapped");
            c.call("SET", "trapped", "1", "PX", "100"); // 켜기 전에 정리되지 않게 여유를 둔다
            trap.armed.set(true);
            await(() -> !trap.armed.get());
            c.call("SET", "later", "1", "PX", "1");
            await(() -> c.call("DBSIZE").equals(0L));
        }
    }

    @Test
    @DisplayName("다시 쓰기에 실패하면 임시 파일을 지우고, 간격을 두고 다시 시도한다")
    void failedRewrite() throws Exception {
        Path temp = dir.resolve("test.aof.tmp");
        Database database = new Database(0);
        database.entries.put(Bytes.of("good"), new Database.Entry(Bytes.of("1")));
        AppendLog log = new AppendLog(file());
        try {
            log.rewrite(new Database[]{database});
            byte[] before = Files.readAllBytes(file());
            log.invalidate();
            assertTrue(log.needsRewrite());

            database.entries.put(Bytes.of("bad"), new Database.Entry("지원하지 않는 종류"));
            assertThrows(IllegalStateException.class, () -> log.rewrite(new Database[]{database}));
            assertFalse(Files.exists(temp));
            assertEquals(new String(before), Files.readString(file()));
            assertFalse(log.needsRewrite());
            await(log::needsRewrite);

            database.entries.remove(Bytes.of("bad"));
            log.rewrite(new Database[]{database});
            assertFalse(log.failed());
            log.invalidate();
            assertTrue(log.needsRewrite()); // 성공했으니 다시 바로 시도한다
        } finally {
            log.close();
        }
    }

    @Test
    @DisplayName("기록 도중 예상 밖의 예외가 나도 실패로 표시한다")
    void unexpectedAppendFailure() throws Exception {
        AppendLog log = new AppendLog(file());
        try {
            log.rewrite(new Database[0]);
            assertThrows(NullPointerException.class, () -> log.append(List.of(new AppendLog.Record(0, null))));
            assertTrue(log.failed());
            assertFalse(log.append(List.of(new AppendLog.Record(0, new Bytes[]{Bytes.of("PING")}))));
        } finally {
            log.close();
        }
    }
}
