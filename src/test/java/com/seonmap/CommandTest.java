package com.seonmap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandTest {

    private SeonMapServer server;
    private RawClient client;

    @BeforeEach
    void start() throws IOException {
        server = SeonMapServer.start(SeonMapConfig.memory(0));
        client = new RawClient(server.port());
    }

    @AfterEach
    void stop() throws IOException {
        client.close();
        server.close();
    }

    private void expect(Object expected, String... command) throws IOException {
        assertEquals(expected, client.call(command), String.join(" ", command));
    }

    private void expectError(String prefix, String... command) throws IOException {
        Object reply = client.call(command);
        assertTrue(reply instanceof String text && text.startsWith("-" + prefix),
                String.join(" ", command) + " -> " + reply);
    }

    @Test
    @DisplayName("string: 저장, 조건부 저장, 증가")
    void strings() throws IOException {
        expect("OK", "SET", "k", "한글 값");
        expect("한글 값", "get", "k");
        expect(null, "SET", "k", "x", "NX");
        expect(null, "SET", "none", "x", "XX");
        expect("한글 값", "SET", "k", "new", "GET");
        expect("new", "GETDEL", "k");
        expect(0L, "EXISTS", "k");

        expect(1L, "INCR", "n");
        expect(11L, "INCRBY", "n", "10");
        expect("11.5", "INCRBYFLOAT", "n", "0.5");
        expectError("ERR value is not an integer", "INCR", "n");
        expectError("ERR value is not a valid float", "INCRBYFLOAT", "n", "1e9999");
        expect("OK", "SET", "max", Long.toString(Long.MAX_VALUE));
        expectError("ERR increment", "INCR", "max");

        expect("OK", "MSET", "a", "1", "b", "2");
        expect(Arrays.asList("1", null, "2"), "MGET", "a", "zz", "b");
        expect(0L, "MSETNX", "a", "9", "c", "9");
        expect(null, "GET", "c");
        expect(3L, "APPEND", "a", "23");
        expect("23", "GETRANGE", "a", "-2", "-1");
    }

    @Test
    @DisplayName("만료: TTL, 조건, 지난 시각, 실제 만료")
    void expiry() throws Exception {
        expect("OK", "SET", "k", "v", "EX", "100");
        expect(100L, "TTL", "k");
        expect("OK", "SET", "k", "v2", "KEEPTTL");
        expect(100L, "TTL", "k");
        expect("OK", "SET", "k", "v3");
        expect(-1L, "TTL", "k");
        expect(-2L, "TTL", "none");
        expect(0L, "EXPIRE", "k", "10", "XX");
        expect(1L, "EXPIRE", "k", "10", "NX");
        expect(0L, "EXPIRE", "k", "5", "GT");
        expect(1L, "PERSIST", "k");
        expectError("ERR invalid expire", "SET", "k", "v", "EX", "0");
        expectError("ERR invalid expire", "EXPIRE", "k", Long.toString(Long.MAX_VALUE));
        expect(1L, "EXPIRE", "k", "-1");
        expect(0L, "EXISTS", "k");

        expect("OK", "SET", "short", "v", "PX", "50");
        Thread.sleep(80);
        expect(null, "GET", "short");
    }

    @Test
    @DisplayName("list: 양쪽 추가, 범위, 자르기, 삭제")
    void lists() throws IOException {
        expect(3L, "RPUSH", "l", "a", "b", "c");
        expect(4L, "LPUSH", "l", "z");
        expect(List.of("z", "a", "b", "c"), "LRANGE", "l", "0", "-1");
        expect(List.of("b", "c"), "LRANGE", "l", "-2", "100");
        expect("c", "LINDEX", "l", "-1");
        expect("OK", "LTRIM", "l", "1", "2");
        expect(List.of("a", "b"), "LRANGE", "l", "0", "-1");
        expect("OK", "LSET", "l", "0", "b");
        expect(3L, "RPUSH", "l", "x");
        expect(1L, "LREM", "l", "-1", "b");
        expect(List.of("b", "x"), "LRANGE", "l", "0", "-1");
        expect("x", "RPOPLPUSH", "l", "l");
        expect(List.of("x", "b"), "LPOP", "l", "5");
        expect(0L, "EXISTS", "l");
        expect(null, "LPOP", "l");
        expect(0L, "LPUSHX", "l", "a");
    }

    @Test
    @DisplayName("hash: 저장, 조회, 증가, 비면 키 삭제")
    void hashes() throws IOException {
        expect(2L, "HSET", "h", "a", "1", "b", "2");
        expect(0L, "HSET", "h", "a", "5");
        expect(List.of("a", "5", "b", "2"), "HGETALL", "h");
        expect(Arrays.asList("5", null), "HMGET", "h", "a", "x");
        expect(7L, "HINCRBY", "h", "a", "2");
        expect(List.of("0", List.of("b", "2")), "HSCAN", "h", "0", "MATCH", "b*");
        expect(2L, "HDEL", "h", "a", "b", "c");
        expect("none", "TYPE", "h");
        expectError("ERR wrong number", "HSET", "h", "a", "1", "b");
    }

    @Test
    @DisplayName("set: 추가, 집합 연산, 꺼내기")
    void sets() throws IOException {
        expect(2L, "SADD", "s", "a", "b", "a");
        expect(2L, "SADD", "t", "b", "c");
        assertEquals(Set.of("b"), members("SINTER", "s", "t"));
        assertEquals(Set.of("a", "b", "c"), members("SUNION", "s", "t"));
        assertEquals(Set.of("a"), members("SDIFF", "s", "t"));
        expect(0L, "SINTERSTORE", "out", "s", "none");
        expect(1L, "SMOVE", "s", "t", "a");
        expect(3L, "SCARD", "t");
        assertEquals(Set.of("a", "b", "c"), members("SPOP", "t", "10"));
        expect(0L, "EXISTS", "t");
        expect(null, "SPOP", "t");
    }

    private Set<Object> members(String... command) throws IOException {
        return Set.copyOf((List<?>) client.call(command));
    }

    @Test
    @DisplayName("zset: 점수 순서, 범위, 옵션")
    void sortedSets() throws IOException {
        expect(3L, "ZADD", "z", "3", "c", "1", "a", "1", "B");
        expect(List.of("B", "a", "c"), "ZRANGE", "z", "0", "-1");
        expect(List.of("c", "3", "a", "1"), "ZREVRANGE", "z", "0", "1", "WITHSCORES");
        expect(List.of("c"), "ZRANGEBYSCORE", "z", "(1", "+inf");
        expect(List.of("a"), "ZRANGEBYSCORE", "z", "-inf", "1.7661E12", "LIMIT", "1", "1");
        expect(List.of("c", "a"), "ZRANGE", "z", "+inf", "0", "BYSCORE", "REV", "LIMIT", "0", "2");
        expect(0L, "ZADD", "z", "GT", "0", "c");
        expect("3", "ZSCORE", "z", "c");
        expect(1L, "ZADD", "z", "CH", "9", "c");
        expect(null, "ZADD", "z", "NX", "INCR", "1", "c");
        expect("10.5", "ZINCRBY", "z", "1.5", "c");
        expect(2L, "ZRANK", "z", "c");
        expect(0L, "ZREVRANK", "z", "c");
        expect(2L, "ZCOUNT", "z", "1", "1");
        expect(0L, "ZADD", "missing", "XX", "1", "a");
        expect(0L, "EXISTS", "missing");
        expectError("ERR value is not a valid float", "ZADD", "z", "1", "ok", "nan", "bad");
        expect(null, "ZSCORE", "z", "ok");
        expect(List.of("B", "1"), "ZPOPMIN", "z");
        expect(2L, "ZREMRANGEBYRANK", "z", "0", "-1");
        expect(0L, "EXISTS", "z");
    }

    @Test
    @DisplayName("종류가 다른 값에 쓰면 WRONGTYPE, 값은 그대로")
    void wrongType() throws IOException {
        expect(1L, "RPUSH", "l", "a");
        expectError("WRONGTYPE", "GET", "l");
        expectError("WRONGTYPE", "ZADD", "l", "1", "a");
        expectError("WRONGTYPE", "SADD", "l", "a");
        expect("OK", "SET", "str", "v");
        expectError("WRONGTYPE", "RPOPLPUSH", "l", "str");
        expect(List.of("a"), "LRANGE", "l", "0", "-1");
    }

    @Test
    @DisplayName("키: 패턴 검색, 이름 변경, DB 분리")
    void keys() throws IOException {
        expect("OK", "MSET", "user:1", "a", "user:2", "b", "other", "c");
        assertEquals(Set.of("user:1", "user:2"), members("KEYS", "user:[0-9]"));
        assertEquals(Set.of("user:1"), members("KEYS", "u*:[^2]"));
        List<?> scan = (List<?>) client.call("SCAN", "0", "MATCH", "user:*", "COUNT", "1");
        assertEquals("0", scan.getFirst());
        assertEquals(2, ((List<?>) scan.get(1)).size());
        expect("OK", "RENAME", "other", "user:1");
        expect("c", "GET", "user:1");
        expectError("ERR no such key", "RENAME", "other", "x");
        expect("OK", "SELECT", "1");
        expect(0L, "DBSIZE");
        expect("OK", "SET", "only", "1");
        expect("OK", "FLUSHDB");
        expect("OK", "SELECT", "0");
        expect(2L, "DBSIZE");
        expectError("ERR DB index", "SELECT", "16");
    }

    @Test
    @DisplayName("트랜잭션: 실행, 취소, 잘못된 명령")
    void transactions() throws IOException {
        expect("OK", "MULTI");
        expect("QUEUED", "SET", "k", "1");
        expect("QUEUED", "LPUSH", "k", "x");
        expect("QUEUED", "INCR", "k");
        List<?> replies = (List<?>) client.call("EXEC");
        assertEquals("OK", replies.get(0));
        assertTrue(((String) replies.get(1)).startsWith("-WRONGTYPE"));
        assertEquals(2L, replies.get(2));

        expect("OK", "MULTI");
        expect("QUEUED", "SET", "k", "9");
        expectError("ERR unknown command", "NOPE");
        expectError("EXECABORT", "EXEC");
        expect("2", "GET", "k");

        expect("OK", "MULTI");
        expect("QUEUED", "SET", "k", "9");
        expect("OK", "DISCARD");
        expectError("ERR EXEC without MULTI", "EXEC");
    }

    @Test
    @DisplayName("WATCH: 다른 연결이 바꾸거나 만료되면 실행하지 않는다")
    void watch() throws Exception {
        try (RawClient other = new RawClient(server.port())) {
            expect("OK", "SET", "k", "1");
            expect("OK", "WATCH", "k");
            other.call("SET", "k", "2");
            expect("OK", "MULTI");
            expect("QUEUED", "DEL", "k");
            expect(null, "EXEC");
            expect("2", "GET", "k");

            expect("OK", "SET", "t", "1", "PX", "50");
            expect("OK", "WATCH", "t");
            Thread.sleep(80);
            expect("OK", "MULTI");
            expect("QUEUED", "SET", "t", "x");
            expect(null, "EXEC");

            expect("OK", "WATCH", "k");
            other.call("SET", "unrelated", "2");
            expect("OK", "MULTI");
            expect("QUEUED", "DEL", "k");
            expect(List.of(1L), "EXEC");
        }
    }

    @Test
    @DisplayName("여러 연결이 동시에 올려도 빠지는 값이 없다")
    void concurrentIncrements() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> jobs = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                jobs.add(pool.submit(() -> {
                    try (RawClient own = new RawClient(server.port())) {
                        for (int i = 0; i < 500; i++) {
                            own.call("INCR", "n");
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> job : jobs) {
                job.get();
            }
        }
        expect("4000", "GET", "n");
    }

    @Test
    @DisplayName("한꺼번에 보낸 명령은 순서대로 응답한다")
    void pipelining() throws IOException {
        for (int i = 0; i < 1000; i++) {
            client.send("INCR", "p");
        }
        for (long i = 1; i <= 1000; i++) {
            assertEquals(i, client.read());
        }
    }

    @Test
    @DisplayName("Pub/Sub: 채널과 패턴, 해지 후에는 받지 않는다")
    void pubSub() throws IOException {
        try (RawClient subscriber = new RawClient(server.port())) {
            assertEquals(List.of("subscribe", "news", 1L), subscriber.call("SUBSCRIBE", "news"));
            assertEquals(List.of("psubscribe", "n*", 2L), subscriber.call("PSUBSCRIBE", "n*"));
            expect(2L, "PUBLISH", "news", "hi");
            assertEquals(List.of("message", "news", "hi"), subscriber.read());
            assertEquals(List.of("pmessage", "n*", "news", "hi"), subscriber.read());
            assertEquals(List.of("unsubscribe", "news", 1L), subscriber.call("UNSUBSCRIBE"));
            assertEquals(List.of("pong", ""), subscriber.call("PING"));
            expect(1L, "PUBLISH", "news", "again");
        }
    }

    @Test
    @DisplayName("RESP3 로 바꾸면 응답 형식이 달라진다")
    void resp3() throws IOException {
        List<?> hello = (List<?>) client.call("HELLO", "3");
        assertEquals(3L, hello.get(hello.indexOf("proto") + 1));
        expect(1L, "ZADD", "z", "1.5", "a");
        expect(List.of(List.of("a", "1.5")), "ZRANGE", "z", "0", "-1", "WITHSCORES");
        expect(null, "GET", "none");
        expectError("NOPROTO", "HELLO", "4");
    }

    @Test
    @DisplayName("지원하지 않는 명령과 잘못된 형식은 조용히 넘어가지 않는다")
    void unsupported() throws IOException {
        expectError("ERR unknown command 'EVAL'", "EVAL", "return 1", "0");
        expectError("ERR wrong number", "GET");
        client.sendRaw("GET / HTTP/1.1\r\n\r\n".getBytes());
        assertTrue(((String) client.read()).startsWith("-ERR Protocol error"));
        assertThrows(IOException.class, () -> client.read());
    }
}
