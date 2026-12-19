package com.seonmap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccessTest {

    @Test
    @DisplayName("비밀번호가 있으면 인증 전에는 아무 명령도 받지 않는다")
    void password() throws IOException {
        try (SeonMapServer server = SeonMapServer.start(SeonMapConfig.memory(0).withPassword("pw"));
             RawClient client = new RawClient(server.port())) {
            assertTrue(((String) client.call("GET", "k")).startsWith("-NOAUTH"));
            assertTrue(((String) client.call("MULTI")).startsWith("-NOAUTH"));
            assertTrue(((String) client.call("HELLO", "3")).startsWith("-NOAUTH"));
            assertTrue(((String) client.call("AUTH", "wrong")).startsWith("-WRONGPASS"));
            assertTrue(((String) client.call("AUTH", "someone", "pw")).startsWith("-WRONGPASS"));
            assertInstanceOf(List.class, client.call("HELLO", "3", "AUTH", "default", "pw"));
            assertNull(client.call("GET", "k"));
        }
    }

    @Test
    @DisplayName("인증 전에는 큰 요청을 거부한다")
    void unauthenticatedLimit() throws IOException {
        try (SeonMapServer server = SeonMapServer.start(SeonMapConfig.memory(0).withPassword("pw"));
             RawClient client = new RawClient(server.port())) {
            client.sendRaw("*2\r\n$4\r\nAUTH\r\n$500000000\r\n".getBytes());
            assertTrue(((String) client.read()).startsWith("-ERR Protocol error"));
        }
    }

    @Test
    @DisplayName("비밀번호 없이 외부 주소로 열 수 없다")
    void externalNeedsPassword() throws IOException {
        SeonMapConfig external = SeonMapConfig.memory(0).withHost("0.0.0.0");
        assertThrows(IllegalArgumentException.class, () -> SeonMapServer.start(external));
        SeonMapServer.start(external.withPassword("pw")).close();
    }

    @Test
    @DisplayName("포트가 사용 중이면 이유를 알리고, 닫은 포트는 바로 다시 쓴다")
    void port() throws IOException {
        int port;
        try (SeonMapServer server = SeonMapServer.start(SeonMapConfig.memory(0))) {
            port = server.port();
            IOException error = assertThrows(IOException.class, () -> SeonMapServer.start(SeonMapConfig.memory(port)));
            assertTrue(error.getMessage().contains("포트 " + port), error.getMessage());
        }
        SeonMapServer.start(SeonMapConfig.memory(port)).close();
    }

    @Test
    @DisplayName("연결 수 제한을 넘으면 거부하고, 빈자리가 나면 다시 받는다")
    void maxClients() throws Exception {
        try (SeonMapServer server = SeonMapServer.start(SeonMapConfig.memory(0).withMaxClients(1))) {
            try (RawClient first = new RawClient(server.port()); RawClient second = new RawClient(server.port())) {
                assertEquals("PONG", first.call("PING"));
                assertTrue(((String) second.read()).startsWith("-ERR max number"));
            }
            Thread.sleep(200);
            try (RawClient third = new RawClient(server.port())) {
                assertEquals("PONG", third.call("PING"));
            }
        }
    }

    @Test
    @DisplayName("설정을 출력해도 비밀번호가 드러나지 않는다")
    void passwordIsMasked() {
        assertFalse(SeonMapConfig.memory(0).withPassword("secret-pw").toString().contains("secret-pw"));
    }
}
