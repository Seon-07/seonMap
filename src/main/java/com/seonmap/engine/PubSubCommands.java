package com.seonmap.engine;

import com.seonmap.engine.Command.Kind;
import com.seonmap.store.Bytes;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

final class PubSubCommands {

    private PubSubCommands() {
    }

    static void register(Engine engine) {
        engine.register("PUBLISH", 3, Kind.READ, c -> c.engine.publish(c.arg(1), c.arg(2)));
        engine.register("SUBSCRIBE", -2, Kind.SESSION, c -> subscribe(c, "subscribe", false));
        engine.register("PSUBSCRIBE", -2, Kind.SESSION, c -> subscribe(c, "psubscribe", true));
        engine.register("UNSUBSCRIBE", -1, Kind.SESSION, c -> unsubscribe(c, "unsubscribe", false));
        engine.register("PUNSUBSCRIBE", -1, Kind.SESSION, c -> unsubscribe(c, "punsubscribe", true));
    }

    private static Object subscribe(Call c, String kind, boolean pattern) {
        for (Bytes name : c.argsFrom(1)) {
            c.engine.subscribe(c.client, name, pattern);
            confirm(c, kind, name);
        }
        return Reply.NONE;
    }

    private static Object unsubscribe(Call c, String kind, boolean pattern) {
        Set<Bytes> current = pattern ? c.client.patterns : c.client.channels;
        List<Bytes> names = c.count() > 1 ? c.argsFrom(1) : List.copyOf(current);
        for (Bytes name : names) {
            c.engine.unsubscribe(c.client, name, pattern);
            confirm(c, kind, name);
        }
        if (names.isEmpty()) {
            confirm(c, kind, null);
        }
        return Reply.NONE;
    }

    /** 메시지와 순서가 뒤바뀌지 않도록 확인 응답도 메시지와 같은 길로 보낸다. */
    private static void confirm(Call c, String kind, Bytes name) {
        long count = c.client.channels.size() + c.client.patterns.size();
        c.client.push(new Reply.Push(Arrays.asList(kind, name, count)));
    }
}
