package com.seonmap.engine;

import com.seonmap.engine.Command.Kind;
import com.seonmap.store.Bytes;
import com.seonmap.store.Database;
import com.seonmap.store.Database.Entry;
import com.seonmap.store.Glob;
import com.seonmap.store.SortedSet;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 키와 만료 시간. */
final class KeyCommands {

    private KeyCommands() {
    }

    static void register(Engine engine) {
        Command.Handler delete = c -> c.argsFrom(1).stream().filter(c::delete).count();
        engine.register("DEL", -2, Kind.WRITE, delete);
        engine.register("UNLINK", -2, Kind.WRITE, delete);
        Command.Handler exists = c -> c.argsFrom(1).stream().filter(key -> c.entry(key) != null).count();
        engine.register("EXISTS", -2, Kind.READ, exists);
        engine.register("TOUCH", -2, Kind.READ, exists);

        engine.register("EXPIRE", -3, Kind.WRITE, c -> expire(c, 1000, false));
        engine.register("PEXPIRE", -3, Kind.WRITE, c -> expire(c, 1, false));
        engine.register("EXPIREAT", -3, Kind.WRITE, c -> expire(c, 1000, true));
        engine.register("PEXPIREAT", -3, Kind.WRITE, c -> expire(c, 1, true));
        engine.register("TTL", 2, Kind.READ, c -> expiry(c, at -> (at - System.currentTimeMillis() + 500) / 1000));
        engine.register("PTTL", 2, Kind.READ, c -> expiry(c, at -> Math.max(0, at - System.currentTimeMillis())));
        engine.register("EXPIRETIME", 2, Kind.READ, c -> expiry(c, at -> at / 1000));
        engine.register("PEXPIRETIME", 2, Kind.READ, c -> expiry(c, at -> at));
        engine.register("PERSIST", 2, Kind.WRITE, c -> {
            Entry entry = c.entry(c.arg(1));
            if (entry == null || entry.expireAt == Database.NO_EXPIRY) {
                return 0L;
            }
            entry.expireAt = Database.NO_EXPIRY;
            c.changed(c.arg(1));
            return 1L;
        });

        engine.register("TYPE", 2, Kind.READ, c -> {
            Entry entry = c.entry(c.arg(1));
            return new Reply.Simple(entry == null ? "none" : typeOf(entry.value));
        });
        engine.register("KEYS", 2, Kind.READ, c -> keys(c, c.arg(1), null));
        engine.register("SCAN", -2, Kind.READ, KeyCommands::scan);
        engine.register("RENAME", 3, Kind.WRITE, c -> {
            rename(c);
            return Reply.OK;
        });
        engine.register("RENAMENX", 3, Kind.WRITE, c -> {
            if (c.entry(c.arg(1)) != null && c.entry(c.arg(2)) != null) {
                return 0L;
            }
            rename(c);
            return 1L;
        });
    }

    private static Object expire(Call c, long unit, boolean absolute) {
        Bytes key = c.arg(1);
        long at;
        try {
            at = Math.multiplyExact(c.longArg(2), unit);
            if (!absolute) {
                at = Math.addExact(at, System.currentTimeMillis());
            }
        } catch (ArithmeticException e) {
            throw CommandException.invalidExpiry();
        }
        boolean nx = false;
        boolean xx = false;
        boolean gt = false;
        boolean lt = false;
        for (int i = 3; i < c.count(); i++) {
            switch (c.option(i)) {
                case "NX" -> nx = true;
                case "XX" -> xx = true;
                case "GT" -> gt = true;
                case "LT" -> lt = true;
                default -> throw CommandException.syntax();
            }
        }
        if ((nx && (xx || gt || lt)) || (gt && lt)) {
            throw new CommandException("ERR NX and XX, GT or LT options at the same time are not compatible");
        }
        Entry entry = c.entry(key);
        if (entry == null) {
            return 0L;
        }
        boolean persistent = entry.expireAt == Database.NO_EXPIRY;
        // 만료 시간이 없는 키는 무한히 긴 것으로 비교한다
        if ((nx && !persistent) || (xx && persistent)
                || (gt && (persistent || at <= entry.expireAt))
                || (lt && !persistent && at >= entry.expireAt)) {
            return 0L;
        }
        expireAt(c, key, entry, at);
        return 1L;
    }

    static void expireAt(Call c, Bytes key, Entry entry, long at) {
        if (c.engine.inPast(at)) {
            c.delete(key);
            c.log(Bytes.of("DEL"), key);
            return;
        }
        entry.expireAt = at;
        c.changed(key);
        c.log(Bytes.of("PEXPIREAT"), key, Bytes.of(Long.toString(at)));
    }

    private static Object expiry(Call c, java.util.function.LongUnaryOperator convert) {
        Entry entry = c.entry(c.arg(1));
        if (entry == null) {
            return -2L;
        }
        return entry.expireAt == Database.NO_EXPIRY ? -1L : convert.applyAsLong(entry.expireAt);
    }

    private static String typeOf(Object value) {
        return switch (value) {
            case Bytes ignored -> "string";
            case Map<?, ?> ignored -> "hash";
            case SortedSet ignored -> "zset";
            case Set<?> ignored -> "set";
            default -> "list";
        };
    }

    private static List<Bytes> keys(Call c, Bytes pattern, String type) {
        List<Bytes> result = new ArrayList<>();
        c.db.entries.forEach((key, entry) -> {
            if (!c.engine.expired(entry)
                    && (pattern == null || Glob.matches(pattern, key))
                    && (type == null || type.equalsIgnoreCase(typeOf(entry.value)))) {
                result.add(key);
            }
        });
        return result;
    }

    private static Object scan(Call c) {
        ScanOptions options = ScanOptions.parse(c, 1);
        return options.page(options.isFirst() ? keys(c, options.pattern(), options.type()) : List.of());
    }

    private static void rename(Call c) {
        Bytes from = c.arg(1);
        Bytes to = c.arg(2);
        Entry entry = c.entry(from);
        if (entry == null) {
            throw new CommandException("ERR no such key");
        }
        if (!from.equals(to)) {
            c.db.entries.remove(from);
            c.db.entries.put(to, entry);
            c.changed(from);
            c.changed(to);
        }
    }
}
