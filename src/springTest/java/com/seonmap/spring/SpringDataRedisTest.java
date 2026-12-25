package com.seonmap.spring;

import com.seonmap.SeonMapServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 의존성과 spring.data.redis 설정만으로 실제 Lettuce 가 붙는지 확인한다. */
class SpringDataRedisTest {

    @Configuration
    @EnableAutoConfiguration
    static class App {
    }

    @TempDir
    Path dir;

    private int port;
    private ConfigurableApplicationContext context;
    private StringRedisTemplate redis;

    @BeforeEach
    void start() throws IOException {
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        open();
    }

    private void open(String... extra) {
        String[] args = {"--spring.data.redis.port=" + port, "--spring.data.redis.password=test-pw",
                "--seonmap.file=" + dir.resolve("app.aof")};
        String[] all = java.util.stream.Stream.concat(java.util.Arrays.stream(args), java.util.Arrays.stream(extra))
                .toArray(String[]::new);
        context = SpringApplication.run(App.class, all);
        redis = context.getBean(StringRedisTemplate.class);
    }

    @AfterEach
    void stop() {
        context.close();
    }

    @Test
    @DisplayName("기본 자료형과 만료")
    void dataTypes() {
        redis.opsForValue().set("s", "값", Duration.ofSeconds(100));
        assertEquals("값", redis.opsForValue().get("s"));
        assertEquals(100L, redis.getExpire("s"));
        assertEquals(Boolean.FALSE, redis.opsForValue().setIfAbsent("s", "x", Duration.ofSeconds(1)));
        assertEquals("값", redis.opsForValue().getAndDelete("s"));
        assertNull(redis.opsForValue().get("s"));

        redis.opsForList().rightPushAll("l", "a", "b", "c");
        assertEquals(List.of("b", "c"), redis.opsForList().range("l", 1, -1));
        redis.opsForHash().put("h", "f", "v");
        assertEquals(Map.of("f", "v"), redis.opsForHash().entries("h"));
        redis.opsForSet().add("set", "x", "y");
        assertEquals(Set.of("x", "y"), redis.opsForSet().members("set"));

        redis.opsForZSet().add("z", "later", 1766100000000d);
        redis.opsForZSet().add("z", "now", 5);
        assertEquals(Set.of("now"), redis.opsForZSet().rangeByScore("z", Double.NEGATIVE_INFINITY, 10, 0, 100));
        assertEquals(1766100000000d, redis.opsForZSet().score("z", "later"));
        assertEquals(2, redis.opsForZSet().rangeWithScores("z", 0, -1).size());
        assertEquals("now", redis.opsForZSet().popMin("z").getValue());
    }

    @Test
    @DisplayName("SCAN 과 파이프라인")
    void scanAndPipeline() {
        List<Object> replies = redis.executePipelined((RedisCallback<Object>) connection -> {
            for (int i = 0; i < 50; i++) {
                connection.stringCommands().set(("key:" + i).getBytes(), "v".getBytes());
            }
            return null;
        });
        assertEquals(50, replies.size());
        try (var cursor = redis.scan(ScanOptions.scanOptions().match("key:*").count(10).build())) {
            assertEquals(50, cursor.stream().distinct().count());
        }
    }

    @Test
    @DisplayName("WATCH 한 키가 바뀌면 트랜잭션이 실행되지 않는다")
    void optimisticLock() {
        redis.opsForValue().set("k", "1");
        assertEquals(1, deleteWatched(false).size());
        redis.opsForValue().set("k", "1");
        List<Object> conflicted = deleteWatched(true);
        assertTrue(conflicted == null || conflicted.isEmpty());
        assertEquals("changed", redis.opsForValue().get("k"));
    }

    private List<Object> deleteWatched(boolean conflict) {
        return redis.execute(new SessionCallback<>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> List<Object> execute(RedisOperations<K, V> operations) {
                operations.watch((K) "k");
                if (conflict) {
                    redis.opsForValue().set("k", "changed");
                }
                operations.multi();
                operations.delete((K) "k");
                return operations.exec();
            }
        });
    }

    @Test
    @DisplayName("Pub/Sub 리스너가 메시지를 받는다")
    void pubSub() throws Exception {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(context.getBean(RedisConnectionFactory.class));
        container.addMessageListener((message, pattern) -> received.add(new String(message.getBody())),
                new ChannelTopic("news"));
        container.afterPropertiesSet();
        container.start();
        try {
            redis.convertAndSend("news", "hello");
            assertEquals("hello", received.poll(5, TimeUnit.SECONDS));
        } finally {
            container.stop();
            container.destroy();
        }
    }

    @Test
    @DisplayName("앱을 다시 켜도 데이터가 남는다")
    void restart() {
        redis.opsForValue().set("refresh:user", "token", Duration.ofDays(14));
        context.close();
        open();
        assertEquals("token", redis.opsForValue().get("refresh:user"));
        assertTrue(redis.getExpire("refresh:user") > 1_200_000);
    }

    @Test
    @DisplayName("설정으로 끄거나 메모리 전용으로 쓸 수 있다")
    void options() {
        context.close();
        open("--seonmap.enabled=false");
        assertTrue(context.getBeansOfType(SeonMapServer.class).isEmpty());
        context.close();

        Path unused = dir.resolve("unused.aof");
        open("--seonmap.persistence=false", "--seonmap.file=" + unused);
        assertNotNull(context.getBean(SeonMapServer.class));
        redis.opsForValue().set("a", "b");
        assertFalse(Files.exists(unused));
    }

    private boolean isRunning(String... extra) {
        context.close();
        open(extra);
        return !context.getBeansOfType(SeonMapServer.class).isEmpty();
    }

    @Test
    @DisplayName("연결 설정이 다른 서버를 가리키면 직접 켜지 않는 한 켜지 않는다")
    void remoteRedis() {
        assertFalse(isRunning("--spring.data.redis.host=redis.example.com"));
        assertFalse(isRunning("--spring.data.redis.url=redis://user:secret@redis.example.com:6379"));
        assertFalse(isRunning("--spring.data.redis.host=localhost", "--spring.data.redis.url=redis://10.0.0.5:6379"));
        assertFalse(isRunning("--spring.data.redis.sentinel.master=main",
                "--spring.data.redis.sentinel.nodes=10.0.0.5:26379"));
        assertFalse(isRunning("--spring.data.redis.cluster.nodes=10.0.0.5:7000,10.0.0.6:7000"));
        assertFalse(isRunning("--spring.data.redis.cluster.nodes[0]=10.0.0.5:7000"));
        assertFalse(isRunning("--spring.data.redis.masterreplica.nodes=10.0.0.5:6379,10.0.0.6:6379"));
        assertFalse(isRunning("--spring.data.redis.masterreplica.nodes[0]=10.0.0.5:6379"));

        assertTrue(isRunning("--spring.data.redis.host=redis.example.com", "--seonmap.enabled=true"));
        assertTrue(isRunning("--spring.data.redis.host=redis.example.com", "--seonmap.host=127.0.0.1"));
        assertTrue(isRunning("--spring.data.redis.host=127.0.0.1"));
        assertTrue(isRunning("--spring.data.redis.host=::1"));
        assertTrue(isRunning("--spring.data.redis.host=0:0:0:0:0:0:0:1"));
        assertTrue(isRunning("--spring.data.redis.url=redis://[::1]:" + port));
        assertTrue(isRunning("--spring.data.redis.url=redis://LOCALHOST:" + port));
    }

    @Test
    @DisplayName("포트를 0 으로 두면 컨텍스트마다 빈 포트로 따로 뜬다")
    void freePort() {
        context.close();
        port = 0;
        open("--seonmap.persistence=false");
        String[] args = {"--spring.data.redis.port=6379", "--seonmap.port=0", "--seonmap.persistence=false"};
        try (ConfigurableApplicationContext other = SpringApplication.run(App.class, args)) {
            StringRedisTemplate otherRedis = other.getBean(StringRedisTemplate.class);
            redis.opsForValue().set("k", "first");
            assertNull(otherRedis.opsForValue().get("k"));
            otherRedis.opsForValue().set("k", "second");
            assertEquals("first", redis.opsForValue().get("k"));
            assertEquals("second", otherRedis.opsForValue().get("k"));
        }
    }

    @Test
    @DisplayName("url 을 쓰면서 빈 포트를 고르게 하면 이유를 알리고 멈춘다")
    void freePortWithUrl() {
        String[] args = {"--spring.data.redis.url=redis://user:secret@localhost:6379", "--spring.data.redis.port=0",
                "--seonmap.persistence=false"};
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> SpringApplication.run(App.class, args).close());
        assertTrue(error.getMessage().contains("spring.data.redis.url"), error.getMessage());
        assertFalse(error.getMessage().contains("secret"), error.getMessage());
    }

    @Test
    @DisplayName("recover 를 켜면 손상된 파일로도 켜진다")
    void recover() throws IOException {
        redis.opsForValue().set("k", "v");
        context.close();
        Files.writeString(dir.resolve("app.aof"), "garbage", StandardOpenOption.APPEND);
        open("--seonmap.recover=true");
        assertEquals("v", redis.opsForValue().get("k"));
    }
}
