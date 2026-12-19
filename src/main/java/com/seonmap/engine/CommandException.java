package com.seonmap.engine;

/** 클라이언트에 오류 응답으로 돌려줄 예외. */
final class CommandException extends RuntimeException {

    CommandException(String message) {
        super(message, null, false, false);
    }

    static CommandException syntax() {
        return new CommandException("ERR syntax error");
    }

    static CommandException notInteger() {
        return new CommandException("ERR value is not an integer or out of range");
    }

    static CommandException invalidExpiry() {
        return new CommandException("ERR invalid expire time");
    }
}
