package com.seonmap.engine;

import com.seonmap.store.Bytes;
import com.seonmap.store.Glob;

import java.util.List;

/**
 * SCAN 계열의 공통 인자. 첫 호출에 전부 돌려주고 커서 0 으로 끝낸다.
 * COUNT 는 원래 힌트일 뿐이라 이렇게 해도 명령의 약속(있던 원소를 빠뜨리지 않음)을 지킨다.
 */
record ScanOptions(Boolean isFirst, Bytes pattern, String type, Boolean isNoValues) {

    static ScanOptions parse(Call c, int cursorIndex) {
        String cursor = c.arg(cursorIndex).toString();
        if (!cursor.matches("\\d{1,20}")) {
            throw new CommandException("ERR invalid cursor");
        }
        Bytes pattern = null;
        String type = null;
        boolean noValues = false;
        for (int i = cursorIndex + 1; i < c.count(); i++) {
            switch (c.option(i)) {
                case "MATCH" -> pattern = c.arg(++i);
                case "COUNT" -> {
                    if (c.longArg(++i) < 1) {
                        throw CommandException.syntax();
                    }
                }
                case "TYPE" -> type = c.arg(++i).toString();
                case "NOVALUES" -> noValues = true;
                default -> throw CommandException.syntax();
            }
        }
        return new ScanOptions(cursor.equals("0"), pattern, type, noValues);
    }

    boolean accepts(Bytes item) {
        return isFirst && (pattern == null || Glob.matches(pattern, item));
    }

    Object page(List<?> items) {
        return List.of("0", items);
    }
}
