package com.seonmap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersistenceTest {

    @TempDir
    Path dir;

    @FunctionalInterface
    private interface Work {
        void run(RawClient client) throws Exception;
    }

    private Path file() {
        return dir.resolve("nested/test.aof");
    }

    private void session(Work work) throws Exception {
        try (SeonMapServer server = SeonMapServer.start(SeonMapConfig.memory(0).withFile(file()));
             RawClient client = new RawClient(server.port())) {
            work.run(client);
        }
    }

    @Test
    @DisplayName("재시작하면 모든 종류의 값과 만료 시각이 돌아온다")
    void restoresEverything() throws Exception {
        session(c -> {
            c.call("SET", "s", "줄\r\n바꿈");
            c.call("SET", "ttl", "v", "EX", "1000");
            c.call("RPUSH", "l", "a", "b");
            c.call("LPOP", "l");
            c.call("HSET", "h", "f", "1");
            c.call("HINCRBYFLOAT", "h", "f", "0.5");
            c.call("SADD", "set", "x", "y", "z");
            c.call("SPOP", "set", "2");
            c.call("ZADD", "z", "1766100000000", "id", "-inf", "low");
            c.call("SELECT", "3");
            c.call("SET", "db3", "yes");
            c.call("MULTI");
            c.call("INCR", "n");
            c.call("INCR", "n");
            c.call("EXEC");
        });
        // 한 번은 추가된 기록에서, 한 번은 압축된 파일에서 복구한다
        for (int round = 0; round < 2; round++) {
            session(c -> {
                assertEquals("줄\r\n바꿈", c.call("GET", "s"));
                long ttl = (Long) c.call("TTL", "ttl");
                assertTrue(ttl > 900 && ttl <= 1000, "ttl=" + ttl);
                assertEquals(List.of("b"), c.call("LRANGE", "l", "0", "-1"));
                assertEquals("1.5", c.call("HGET", "h", "f"));
                assertEquals(1L, c.call("SCARD", "set"));
                assertEquals(List.of("low", "-inf", "id", "1766100000000"),
                        c.call("ZRANGE", "z", "0", "-1", "WITHSCORES"));
                c.call("SELECT", "3");
                assertEquals("yes", c.call("GET", "db3"));
                assertEquals("2", c.call("GET", "n"));
            });
        }
    }

    @Test
    @DisplayName("꺼진 동안 만료된 키는 돌아오지 않고, 만료 후 새로 만든 키는 남는다")
    void expiryAcrossRestart() throws Exception {
        session(c -> {
            c.call("SET", "gone", "1", "PX", "100");
            c.call("INCR", "gone");
            c.call("SET", "again", "5", "PX", "30");
            Thread.sleep(60);
            assertEquals(1L, c.call("INCR", "again"));
        });
        Thread.sleep(120);
        session(c -> {
            assertEquals(0L, c.call("EXISTS", "gone"));
            assertEquals("1", c.call("GET", "again"));
            assertEquals(-1L, c.call("TTL", "again"));
        });
    }

    @Test
    @DisplayName("끝이 어디서 잘려도 그 앞의 명령은 살아난다")
    void truncatedTail() throws Exception {
        session(c -> c.call("SET", "first", "1"));
        byte[] base = Files.readAllBytes(file());
        byte[] tail = "*3\r\n$3\r\nSET\r\n$6\r\nsecond\r\n$1\r\n2\r\n".getBytes(StandardCharsets.UTF_8);
        for (int cut = 1; cut < tail.length; cut++) {
            Files.write(file(), base);
            Files.write(file(), Arrays.copyOf(tail, cut), StandardOpenOption.APPEND);
            session(c -> {
                assertEquals("1", c.call("GET", "first"));
                assertEquals(0L, c.call("EXISTS", "second"));
            });
        }
    }

    @Test
    @DisplayName("끝나지 않은 트랜잭션은 통째로 버린다")
    void truncatedTransaction() throws Exception {
        session(c -> c.call("SET", "a", "old"));
        Files.writeString(file(), "*1\r\n$5\r\nMULTI\r\n*3\r\n$3\r\nSET\r\n$1\r\na\r\n$3\r\nnew\r\n",
                StandardOpenOption.APPEND);
        session(c -> assertEquals("old", c.call("GET", "a")));
    }

    @Test
    @DisplayName("중간이 손상되면 기동을 거부하고 원본을 건드리지 않는다")
    void corruptedFile() throws Exception {
        session(c -> c.call("SET", "a", "1"));
        Files.writeString(file(), "garbage", StandardOpenOption.APPEND);
        byte[] before = Files.readAllBytes(file());
        IOException error = assertThrows(IOException.class, () -> session(c -> { }));
        assertTrue(error.getMessage().contains("손상"), error.getMessage());
        assertEquals(new String(before), Files.readString(file()));
    }

    @Test
    @DisplayName("같은 파일을 두 서버가 열 수 없고, 닫으면 다시 열 수 있다")
    void fileLock() throws Exception {
        session(c -> {
            IOException error = assertThrows(IOException.class, () -> session(other -> { }));
            assertTrue(error.getMessage().contains("다른 앱"), error.getMessage());
        });
        session(c -> assertEquals("PONG", c.call("PING")));
    }

    @Test
    @DisplayName("저장 파일은 소유자만 읽을 수 있다")
    void privateFile() throws Exception {
        session(c -> c.call("SET", "token", "secret"));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
    }
}
