package com.seonmap.engine;

import java.util.Collection;
import java.util.List;

/**
 * 숫자, 바이트열, 목록으로 표현할 수 없는 응답 종류.
 * 응답은 엔진 락 밖에서 전송되므로 저장된 컬렉션을 그대로 담지 말고 복사해서 담는다.
 */
public final class Reply {

    public record Simple(String text) {
    }

    public record Failure(String message) {
    }

    /** 키와 값이 번갈아 나오는 목록. RESP3 에서는 map 이 된다. */
    public record Pairs(List<?> flat) {
    }

    /** RESP3 에서는 set 이 된다. */
    public record Members(Collection<?> items) {
    }

    /** 구독 메시지. RESP3 에서는 push 가 된다. */
    public record Push(List<?> items) {
    }

    public enum NullArray { INSTANCE }

    /** 이미 다른 경로로 응답해서 따로 보낼 것이 없음. */
    public static final Object NONE = new Object();
    public static final Simple OK = new Simple("OK");
    static final Simple QUEUED = new Simple("QUEUED");

    private Reply() {
    }
}
