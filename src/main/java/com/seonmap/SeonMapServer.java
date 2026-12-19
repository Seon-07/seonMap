package com.seonmap;

import com.seonmap.engine.Engine;
import com.seonmap.net.Acceptor;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 같은 JVM 안에서 Redis 처럼 응답하는 서버. 닫을 때까지 포트와 파일을 잡고 있다. */
public final class SeonMapServer implements AutoCloseable {

    private static final System.Logger LOGGER = System.getLogger("com.seonmap");

    private final ServerSocket socket;
    private final Engine engine;
    private final Acceptor acceptor;
    private final ScheduledExecutorService maintenance;

    private SeonMapServer(ServerSocket socket, Engine engine, int maxClients) {
        this.socket = socket;
        this.engine = engine;
        this.maintenance = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("seonmap-maintenance").factory());
        this.maintenance.scheduleWithFixedDelay(this::maintain, 1, 1, TimeUnit.SECONDS);
        this.acceptor = new Acceptor(socket, engine, maxClients);
    }

    public static SeonMapServer start(SeonMapConfig config) throws IOException {
        InetAddress address = InetAddress.getByName(config.host());
        boolean open = config.password() == null || config.password().isEmpty();
        if (open && !address.isLoopbackAddress()) {
            throw new IllegalArgumentException("seonMap 을 외부 주소(" + config.host()
                    + ")로 열려면 비밀번호가 필요합니다. seonmap.password 를 지정하세요");
        }
        ServerSocket socket = new ServerSocket();
        Engine engine = new Engine(config.password());
        try {
            bind(socket, address, config.port());
            if (config.file() != null) {
                engine.open(config.file());
            }
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
        SeonMapServer server = new SeonMapServer(socket, engine, config.maxClients());
        LOGGER.log(Level.INFO, "seonMap 시작: " + config.host() + ":" + server.port()
                + (config.file() == null ? " (메모리 전용)" : " (파일 " + config.file().toAbsolutePath() + ")"));
        return server;
    }

    private static void bind(ServerSocket socket, InetAddress address, int port) throws IOException {
        try {
            socket.bind(new InetSocketAddress(address, port), 128);
        } catch (IOException e) {
            throw new IOException("seonMap 포트 " + port + " 을 열 수 없습니다. 다른 앱이나 Redis 가 쓰고 있다면 "
                    + "spring.data.redis.port 를 바꾸세요", e);
        }
    }

    public int port() {
        return socket.getLocalPort();
    }

    private void maintain() {
        try {
            engine.maintain();
        } catch (RuntimeException e) {
            LOGGER.log(Level.ERROR, "seonMap 정리 작업 실패", e);
        }
    }

    @Override
    public void close() {
        acceptor.close();
        maintenance.shutdown();
        engine.close();
    }
}
