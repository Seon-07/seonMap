package com.seonmap;

import java.nio.file.Path;

/**
 * @param host       받을 주소. 127.0.0.1 같은 내부 주소가 아니면 비밀번호가 필수
 * @param port       0 이면 빈 포트를 고른다
 * @param password   비우면 인증 없음
 * @param file       저장 파일. null 이면 메모리에만 둔다
 * @param maxClients 동시에 받을 연결 수
 * @param recover    파일이 손상됐으면 원본을 옆에 남기고 손상 앞까지만 살려서 시작한다. false 면 기동을 거부한다
 */
public record SeonMapConfig(String host, int port, String password, Path file, int maxClients, boolean recover) {

    public SeonMapConfig(String host, int port, String password, Path file, int maxClients) {
        this(host, port, password, file, maxClients, false);
    }

    public static SeonMapConfig memory(int port) {
        return new SeonMapConfig("127.0.0.1", port, null, null, 1000);
    }

    public SeonMapConfig withHost(String value) {
        return new SeonMapConfig(value, port, password, file, maxClients, recover);
    }

    public SeonMapConfig withPassword(String value) {
        return new SeonMapConfig(host, port, value, file, maxClients, recover);
    }

    public SeonMapConfig withFile(Path value) {
        return new SeonMapConfig(host, port, password, value, maxClients, recover);
    }

    public SeonMapConfig withMaxClients(int value) {
        return new SeonMapConfig(host, port, password, file, value, recover);
    }

    public SeonMapConfig withRecover(boolean value) {
        return new SeonMapConfig(host, port, password, file, maxClients, value);
    }

    @Override
    public String toString() {
        return "SeonMapConfig[host=" + host + ", port=" + port + ", password=" + (password == null ? "none" : "***")
                + ", file=" + file + ", maxClients=" + maxClients + ", recover=" + recover + "]";
    }
}
