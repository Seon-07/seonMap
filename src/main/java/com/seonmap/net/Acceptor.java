package com.seonmap.net;

import com.seonmap.engine.Engine;
import com.seonmap.engine.Reply;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 연결을 받아 하나마다 가상 스레드를 붙인다. */
public final class Acceptor implements AutoCloseable {

    private static final System.Logger LOGGER = System.getLogger("com.seonmap");

    private final ServerSocket server;
    private final Engine engine;
    private final int maxClients;
    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
    private long nextId = 1;

    public Acceptor(ServerSocket server, Engine engine, int maxClients) {
        this.server = server;
        this.engine = engine;
        this.maxClients = maxClients;
        Thread.ofPlatform().daemon().name("seonmap-accept").start(this::accept);
    }

    private void accept() {
        while (!server.isClosed()) {
            Socket socket = null;
            try {
                socket = server.accept();
                open(socket);
            } catch (IOException e) {
                closeQuietly(socket);
                if (!server.isClosed()) {
                    LOGGER.log(Level.WARNING, "연결을 받지 못했습니다", e);
                    pause();
                }
            }
        }
    }

    private void open(Socket socket) throws IOException {
        if (sessions.size() >= maxClients) {
            RespWriter.write(socket.getOutputStream(), new Reply.Failure("ERR max number of clients reached"), 2);
            socket.close();
            return;
        }
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        Session[] holder = new Session[1];
        Session session = new Session(nextId++, engine, socket, () -> sessions.remove(holder[0]));
        holder[0] = session;
        sessions.add(session);
        Thread.ofVirtual().name("seonmap-client-" + session.id).start(session);
        if (server.isClosed()) {
            session.close(); // 종료와 겹쳐 close 가 놓친 연결
        }
    }

    /** 파일 디스크립터 부족처럼 바로 풀리지 않는 오류에서 로그와 CPU 를 쏟지 않게 쉰다. */
    private static void pause() {
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 이미 닫힌 소켓
            }
        }
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "포트를 닫지 못했습니다", e);
        }
        sessions.forEach(Session::close);
    }
}
