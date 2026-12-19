package com.seonmap.engine;

/**
 * 명령 정의.
 *
 * @param arity 명령 이름을 포함한 인자 수. 음수면 그 절댓값 이상
 */
record Command(int arity, Kind kind, Handler handler) {

    enum Kind {
        READ,
        WRITE,
        /** 인증 전에도 실행. MULTI 안에서는 쓸 수 없음 */
        PUBLIC,
        /** MULTI 안에서 쌓지 않고 바로 실행 */
        TRANSACTION,
        /** MULTI 안에서 쓸 수 없음 */
        SESSION
    }

    @FunctionalInterface
    interface Handler {
        Object run(Call call);
    }

    boolean accepts(int count) {
        return arity >= 0 ? count == arity : count >= -arity;
    }
}
