package com.seonmap.net;

import com.seonmap.engine.Engine;
import com.seonmap.engine.Reply;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** 연결을 받아 하나마다 스레드를 붙인다. */
public final class Acceptor implements AutoCloseable {

    private static final System.Logger LOGGER = System.getLogger("com.seonmap");

    private final ServerSocket server;
    private final Engine engine;
    private final int maxClients;
    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
    /** 모든 연결의 대기열에 쌓인 양. */
    private final AtomicLong queued = new AtomicLong();
    private final long share;
    private long nextId = 1;

    public Acceptor(ServerSocket server, Engine engine, int maxClients) {
        this.server = server;
        this.engine = engine;
        this.maxClients = maxClients;
        // 연결이 가득 차도 각자의 몫을 더한 양이 합계 한도를 넘지 않게 한다
        this.share = Math.min(1024 * 1024, Session.MAX_QUEUED / Math.max(1, maxClients));
        Thread.ofPlatform().daemon().name("seonmap-accept").start(this::accept);
    }

    private void accept() {
        while (!server.isClosed()) {
            Socket socket = null;
            try {
                socket = server.accept();
                open(socket);
            } catch (Throwable e) { // 여기서 새면 앱을 다시 켤 때까지 연결을 받지 못한다
                reject(socket, e);
            }
        }
    }

    private void reject(Socket socket, Throwable cause) {
        try {
            closeQuietly(socket);
            if (!server.isClosed()) {
                LOGGER.log(Level.WARNING, "연결을 받지 못했습니다", cause);
            }
        } catch (Throwable ignored) {
            // 메모리가 부족하면 로그도 실패할 수 있다
        }
        if (!server.isClosed()) {
            pause();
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
        Session session = new Session(nextId++, engine, socket, queued, share, () -> sessions.remove(holder[0]));
        holder[0] = session;
        sessions.add(session);
        try {
            // 앱의 가상 스레드가 synchronized 안에서 응답을 기다리면 캐리어가 모두 묶여(JDK 21~23) 가상 스레드로는 응답할 수 없다
            Thread.ofPlatform().daemon().name("seonmap-client-" + session.id).start(session);
        } catch (Throwable e) {
            sessions.remove(session); // 남기면 받을 수 있는 연결 수가 줄어든다
            throw e;
        }
        if (server.isClosed()) {
            session.close(); // 종료와 겹쳐 close 가 놓친 연결
        }
    }

    /** 쌓인 응답이 한도를 넘었으면 자리를 붙들고 있는 연결을 끊는다. 1초마다 불린다. */
    public void closeStalled() {
        if (queued.get() > Session.MAX_QUEUED) {
            sessions.forEach(Session::closeIfStalled);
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
