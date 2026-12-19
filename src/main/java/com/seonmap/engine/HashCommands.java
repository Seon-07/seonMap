package com.seonmap.engine;

import com.seonmap.engine.Command.Kind;
import com.seonmap.store.Bytes;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class HashCommands {

    private HashCommands() {
    }

    static void register(Engine engine) {
        engine.register("HSET", -4, Kind.WRITE, HashCommands::set);
        engine.register("HMSET", -4, Kind.WRITE, c -> {
            set(c);
            return Reply.OK;
        });
        engine.register("HSETNX", 4, Kind.WRITE, c -> {
            if (read(c).containsKey(c.arg(2))) {
                return 0L;
            }
            put(c, c.arg(2), c.arg(3));
            return 1L;
        });
        engine.register("HGET", 3, Kind.READ, c -> read(c).get(c.arg(2)));
        engine.register("HMGET", -3, Kind.READ, c -> {
            Map<Bytes, Bytes> hash = read(c);
            List<Object> values = new ArrayList<>();
            c.argsFrom(2).forEach(field -> values.add(hash.get(field)));
            return values;
        });
        engine.register("HGETALL", 2, Kind.READ, c -> {
            List<Bytes> flat = new ArrayList<>();
            read(c).forEach((field, value) -> {
                flat.add(field);
                flat.add(value);
            });
            return new Reply.Pairs(flat);
        });
        engine.register("HKEYS", 2, Kind.READ, c -> List.copyOf(read(c).keySet()));
        engine.register("HVALS", 2, Kind.READ, c -> List.copyOf(read(c).values()));
        engine.register("HLEN", 2, Kind.READ, c -> (long) read(c).size());
        engine.register("HEXISTS", 3, Kind.READ, c -> read(c).containsKey(c.arg(2)) ? 1L : 0L);
        engine.register("HSTRLEN", 3, Kind.READ, c -> {
            Bytes value = read(c).get(c.arg(2));
            return value == null ? 0L : (long) value.length();
        });
        engine.register("HDEL", -3, Kind.WRITE, c -> {
            Map<Bytes, Bytes> hash = read(c);
            long removed = 0;
            for (Bytes field : c.argsFrom(2)) {
                if (hash.containsKey(field)) {
                    hash.remove(field);
                    removed++;
                }
            }
            if (removed > 0) {
                c.changedCollection(c.arg(1), hash.size());
            }
            return removed;
        });
        engine.register("HINCRBY", 4, Kind.WRITE, c -> {
            long delta = c.longArg(3);
            Bytes old = read(c).get(c.arg(2));
            long result;
            try {
                result = Math.addExact(old == null ? 0 : Numbers.parseLong(old), delta);
            } catch (ArithmeticException e) {
                throw new CommandException("ERR increment or decrement would overflow");
            }
            put(c, c.arg(2), Bytes.of(Long.toString(result)));
            return result;
        });
        engine.register("HINCRBYFLOAT", 4, Kind.WRITE, c -> {
            Bytes old = read(c).get(c.arg(2));
            BigDecimal base = old == null ? BigDecimal.ZERO : Numbers.parseDecimal(old);
            Bytes result = Numbers.plain(base.add(Numbers.parseDecimal(c.arg(3))));
            put(c, c.arg(2), result);
            return result;
        });
        engine.register("HSCAN", -3, Kind.READ, c -> {
            ScanOptions options = ScanOptions.parse(c, 2);
            List<Bytes> flat = new ArrayList<>();
            read(c).forEach((field, value) -> {
                if (options.accepts(field)) {
                    flat.add(field);
                    if (!options.isNoValues()) {
                        flat.add(value);
                    }
                }
            });
            return options.page(flat);
        });
    }

    /** 키가 없으면 빈 hash. 읽기와 삭제에만 쓴다. */
    private static Map<Bytes, Bytes> read(Call c) {
        Map<Bytes, Bytes> hash = c.value(c.arg(1), LinkedHashMap.class);
        return hash == null ? Map.of() : hash;
    }

    private static boolean put(Call c, Bytes field, Bytes value) {
        Map<Bytes, Bytes> hash = c.valueOrCreate(c.arg(1), LinkedHashMap.class, () -> new LinkedHashMap<Bytes, Bytes>());
        boolean added = hash.put(field, value) == null;
        c.changed(c.arg(1));
        return added;
    }

    private static Object set(Call c) {
        if (c.count() % 2 != 0) {
            throw new CommandException("ERR wrong number of arguments for 'hset' command");
        }
        long added = 0;
        for (int i = 2; i < c.count(); i += 2) {
            if (put(c, c.arg(i), c.arg(i + 1))) {
                added++;
            }
        }
        return added;
    }
}
