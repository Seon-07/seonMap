package com.seonmap;

import com.seonmap.net.RespReader;
import com.seonmap.store.Bytes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
        session(false, work);
    }

    private void appendText(String text) throws IOException {
        Files.writeString(file(), text, StandardOpenOption.APPEND);
    }

    private void append(String... command) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        RawClient.encode(buffer, command);
        Files.write(file(), buffer.toByteArray(), StandardOpenOption.APPEND);
    }

    private List<Path> damagedCopies() throws IOException {
        try (Stream<Path> files = Files.list(file().getParent())) {
            return files.filter(path -> path.getFileName().toString().startsWith("test.aof.damaged-")).toList();
        }
    }

    /** 하나뿐인 사본의 내용. 다음 확인과 섞이지 않게 지운다. */
    private String takeDamagedCopy() throws IOException {
        assertEquals(1, damagedCopies().size());
        Path copy = damagedCopies().getFirst();
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(copy)));
        String content = Files.readString(copy);
        Files.delete(copy);
        return content;
    }

    private void session(boolean recover, Work work) throws Exception {
        try (SeonMapServer server = SeonMapServer.start(
                SeonMapConfig.memory(0).withFile(file()).withRecover(recover));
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
            assertEquals(new String(tail, 0, cut, StandardCharsets.UTF_8), takeDamagedCopy());
        }
    }

    @Test
    @DisplayName("끝나지 않은 트랜잭션은 통째로 버린다")
    void truncatedTransaction() throws Exception {
        session(c -> c.call("SET", "a", "old"));
        String group = "*1\r\n$5\r\nMULTI\r\n*3\r\n$3\r\nSET\r\n$1\r\na\r\n$3\r\nnew\r\n";
        appendText(group);
        session(c -> assertEquals("old", c.call("GET", "a")));
        assertEquals(group, takeDamagedCopy());
    }

    @Test
    @DisplayName("중간의 길이 값이 깨지면 그 앞까지 살리고 버린 부분은 그대로 남긴다")
    void corruptedLength() throws Exception {
        session(c -> c.call("SET", "a", "1"));
        append("SET", "big", "x".repeat(100_000));
        for (int i = 0; i < 1000; i++) {
            append("SET", "before" + i, "1");
        }
        long start = Files.size(file());
        appendText("*3\r\n$3\r\nSET\r\n$6\r\nbroken\r\n$99999999\r\n1\r\n");
        for (int i = 0; i < 1000; i++) {
            append("SET", "after" + i, "줄\r\n바꿈");
        }
        String whole = Files.readString(file());
        session(c -> {
            assertEquals(1002L, c.call("DBSIZE"));
            assertEquals("1", c.call("GET", "before999"));
        });
        assertEquals(whole.substring((int) start), takeDamagedCopy());
        session(c -> assertEquals(1002L, c.call("DBSIZE")));
        assertEquals(List.of(), damagedCopies());
    }

    @Test
    @DisplayName("묶음의 끝 표시가 깨지면 뒤의 명령을 묶음으로 보지 않고 손상으로 처리한다")
    void corruptedTransactionEnd() throws Exception {
        session(c -> c.call("SET", "a", "1"));
        byte[] base = Files.readAllBytes(file());
        String[] ends = {"*1\r\n$4\r\nEXEZ\r\n", "*1\r\n$5\r\nMULTI\r\n"};
        for (String end : ends) {
            Files.write(file(), base);
            append("MULTI");
            append("SET", "b", "1");
            append("SET", "c", "1");
            appendText(end);
            append("SET", "d", "1");
            append("EXEC");
            String whole = Files.readString(file());
            IOException error = assertThrows(IOException.class, () -> session(c -> { }));
            assertTrue(error.getMessage().contains("손상"), error.getMessage());
            assertEquals(whole, Files.readString(file()));
            assertEquals(List.of(), damagedCopies());

            session(true, c -> {
                assertEquals(1L, c.call("DBSIZE"));
                assertEquals("1", c.call("GET", "a"));
            });
            assertEquals(whole, takeDamagedCopy());
        }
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
    @DisplayName("파일 끝이 0 으로 채워져도 그 앞의 명령은 살아난다")
    void zeroFilledTail() throws Exception {
        session(c -> c.call("SET", "first", "1"));
        byte[] base = Files.readAllBytes(file());
        byte[] tail = "*3\r\n$3\r\nSET\r\n$6\r\nsecond\r\n$1\r\n2\r\n".getBytes(StandardCharsets.UTF_8);
        for (int zeros : new int[]{100, 200_000}) { // 한 번에 읽는 크기보다 짧을 때와 길 때
            for (int cut = 0; cut <= tail.length; cut += zeros > 100 ? 11 : 1) {
                Files.write(file(), base);
                Files.write(file(), Arrays.copyOf(tail, cut), StandardOpenOption.APPEND);
                Files.write(file(), new byte[zeros], StandardOpenOption.APPEND);
                long second = cut == tail.length ? 1 : 0;
                session(c -> {
                    assertEquals("1", c.call("GET", "first"));
                    assertEquals(second, c.call("EXISTS", "second"));
                });
                if (cut % tail.length == 0) {
                    assertEquals(List.of(), damagedCopies());
                } else {
                    assertEquals(new String(tail, 0, cut, StandardCharsets.UTF_8), takeDamagedCopy());
                }
            }
        }
        Files.write(file(), new byte[100]);
        session(c -> assertEquals(0L, c.call("DBSIZE")));
    }

    @Test
    @DisplayName("recover 를 켜면 원본을 남기고 손상 앞까지 살린다")
    void recoverCorruptedFile() throws Exception {
        session(c -> c.call("SET", "a", "1"));
        append("SET", "expired", "1", "PXAT", "1");
        appendText("garbage");
        append("SET", "lost", "1");
        Files.setPosixFilePermissions(file(), PosixFilePermissions.fromString("rw-r--r--"));
        byte[] before = Files.readAllBytes(file());
        Object original = fileKey(file());
        session(true, c -> {
            assertEquals(1L, c.call("DBSIZE"));
            assertEquals("1", c.call("GET", "a"));
            c.call("SET", "b", "2");
        });
        assertEquals(1, damagedCopies().size());
        Path copy = damagedCopies().getFirst();
        assertArrayEquals(before, Files.readAllBytes(copy));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(copy)));
        assertEquals(original, fileKey(copy)); // 복사하지 않아 공간을 더 쓰지 않는다
        session(c -> assertEquals(List.of("1", "2"), c.call("MGET", "a", "b")));
        assertEquals(1, damagedCopies().size());
        assertArrayEquals(before, Files.readAllBytes(copy));
    }

    private static Object fileKey(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class).fileKey();
    }

    @Test
    @DisplayName("실행할 수 없는 기록도 손상으로 보고 recover 로 살린다")
    void recoverFailedReplay() throws Exception {
        session(c -> c.call("SET", "a", "1"));
        append("LPUSH", "a", "x");
        append("SET", "lost", "1");
        IOException error = assertThrows(IOException.class, () -> session(c -> { }));
        assertTrue(error.getMessage().contains("손상"), error.getMessage());
        assertTrue(error.getMessage().contains("seonmap.recover=true"), error.getMessage());
        assertEquals(List.of(), damagedCopies());
        session(true, c -> {
            assertEquals("1", c.call("GET", "a"));
            assertEquals(1L, c.call("DBSIZE"));
        });
        assertEquals(1, damagedCopies().size());
    }

    @Test
    @DisplayName("손상된 묶음은 앞부분이 멀쩡해도 통째로 버린다")
    void recoverDropsDamagedTransaction() throws Exception {
        session(c -> c.call("SET", "a", "old"));
        byte[] base = Files.readAllBytes(file());
        append("MULTI");
        append("SET", "a", "new");
        appendText("garbage");
        session(true, c -> assertEquals("old", c.call("GET", "a")));

        Files.write(file(), base);
        append("SET", "b", "1");
        append("MULTI");
        append("SET", "a", "new");
        append("LPUSH", "a", "x");
        append("EXEC");
        session(true, c -> assertEquals(List.of("old", "1"), c.call("MGET", "a", "b")));
    }

    @Test
    @DisplayName("SPOP 으로 많이 꺼내도 나눠 기록해 다시 읽을 수 있다")
    void largePop() throws Exception {
        List<Object> left = new ArrayList<>();
        session(c -> {
            for (int from = 0; from < 3000; from += 1000) {
                List<String> add = new ArrayList<>(List.of("SADD", "s"));
                IntStream.range(from, from + 1000).forEach(i -> add.add("m" + i));
                c.call(add.toArray(new String[0]));
            }
            assertEquals(2500, ((List<?>) c.call("SPOP", "s", "2500")).size());
            left.addAll((List<?>) c.call("SMEMBERS", "s"));
        });
        assertEquals(500, left.size());
        try (InputStream in = Files.newInputStream(file())) {
            RespReader reader = new RespReader(in);
            Bytes[] args;
            while ((args = reader.read()) != null) {
                assertTrue(args.length <= 1002, args[0] + " " + args.length);
            }
        }
        session(c -> assertEquals(new HashSet<>(left), new HashSet<>((List<?>) c.call("SMEMBERS", "s"))));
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
