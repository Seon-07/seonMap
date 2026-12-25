package com.seonmap.engine;

import com.seonmap.engine.Command.Kind;
import com.seonmap.net.RespReader;
import com.seonmap.store.Bytes;
import com.seonmap.store.Database;
import com.seonmap.store.Database.Entry;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class StringCommands {

    private StringCommands() {
    }

    static void register(Engine engine) {
        engine.register("GET", 2, Kind.READ, c -> string(c, c.arg(1)));
        engine.register("SET", -3, Kind.WRITE, StringCommands::set);
        engine.register("SETNX", 3, Kind.WRITE, c -> {
            if (c.entry(c.arg(1)) != null) {
                return 0L;
            }
            c.put(c.arg(1), c.arg(2));
            return 1L;
        });
        engine.register("SETEX", 4, Kind.WRITE, c -> {
            store(c, c.arg(1), c.arg(3), expireAt("EX", c.longArg(2)));
            return Reply.OK;
        });
        engine.register("PSETEX", 4, Kind.WRITE, c -> {
            store(c, c.arg(1), c.arg(3), expireAt("PX", c.longArg(2)));
            return Reply.OK;
        });
        engine.register("GETSET", 3, Kind.WRITE, c -> {
            Bytes old = string(c, c.arg(1));
            c.put(c.arg(1), c.arg(2));
            return old;
        });
        engine.register("GETDEL", 2, Kind.WRITE, c -> {
            Bytes old = string(c, c.arg(1));
            c.delete(c.arg(1));
            return old;
        });
        engine.register("GETEX", -2, Kind.WRITE, StringCommands::getAndExpire);
        engine.register("STRLEN", 2, Kind.READ, c -> {
            Bytes value = string(c, c.arg(1));
            return value == null ? 0L : (long) value.length();
        });
        engine.register("GETRANGE", 4, Kind.READ, c -> {
            Bytes value = string(c, c.arg(1));
            int[] range = value == null ? null : Call.range(c.longArg(2), c.longArg(3), value.length());
            return range == null ? "" : new Bytes(Arrays.copyOfRange(value.array(), range[0], range[1] + 1));
        });
        engine.register("APPEND", 3, Kind.WRITE, c -> {
            Bytes old = string(c, c.arg(1));
            Bytes added = c.arg(2);
            if (old == null) {
                c.put(c.arg(1), added);
                return (long) added.length();
            }
            // 더 길면 저장은 돼도 재시작할 때 파일을 읽지 못한다
            if ((long) old.length() + added.length() > RespReader.MAX_BULK) {
                throw new CommandException("ERR string exceeds maximum allowed size (proto-max-bulk-len)");
            }
            byte[] joined = Arrays.copyOf(old.array(), old.length() + added.length());
            System.arraycopy(added.array(), 0, joined, old.length(), added.length());
            c.replace(c.arg(1), new Bytes(joined));
            return (long) joined.length;
        });

        engine.register("MGET", -2, Kind.READ, c -> {
            List<Object> values = new ArrayList<>();
            for (Bytes key : c.argsFrom(1)) {
                Entry entry = c.entry(key);
                values.add(entry != null && entry.value instanceof Bytes value ? value : null);
            }
            return values;
        });
        engine.register("MSET", -3, Kind.WRITE, c -> {
            requirePairs(c);
            putAll(c);
            return Reply.OK;
        });
        engine.register("MSETNX", -3, Kind.WRITE, c -> {
            requirePairs(c);
            for (int i = 1; i < c.count(); i += 2) {
                if (c.entry(c.arg(i)) != null) {
                    return 0L;
                }
            }
            putAll(c);
            return 1L;
        });

        engine.register("INCR", 2, Kind.WRITE, c -> increment(c, 1));
        engine.register("DECR", 2, Kind.WRITE, c -> increment(c, -1));
        engine.register("INCRBY", 3, Kind.WRITE, c -> increment(c, c.longArg(2)));
        engine.register("DECRBY", 3, Kind.WRITE, c -> {
            long delta = c.longArg(2);
            if (delta == Long.MIN_VALUE) {
                throw new CommandException("ERR decrement would overflow");
            }
            return increment(c, -delta);
        });
        engine.register("INCRBYFLOAT", 3, Kind.WRITE, c -> {
            Bytes old = string(c, c.arg(1));
            BigDecimal base = old == null ? BigDecimal.ZERO : Numbers.parseDecimal(old);
            Bytes result = Numbers.plain(base.add(Numbers.parseDecimal(c.arg(2))));
            c.replace(c.arg(1), result);
            return result;
        });
    }

    private static Bytes string(Call c, Bytes key) {
        return c.value(key, Bytes.class);
    }

    private static Object set(Call c) {
        Bytes key = c.arg(1);
        long expireAt = Database.NO_EXPIRY;
        boolean nx = false;
        boolean xx = false;
        boolean keepTtl = false;
        boolean get = false;
        for (int i = 3; i < c.count(); i++) {
            String option = c.option(i);
            switch (option) {
                case "NX" -> nx = true;
                case "XX" -> xx = true;
                case "GET" -> get = true;
                case "KEEPTTL" -> keepTtl = true;
                case "EX", "PX", "EXAT", "PXAT" -> {
                    if (expireAt != Database.NO_EXPIRY) {
                        throw CommandException.syntax();
                    }
                    expireAt = expireAt(option, c.longArg(++i));
                }
                default -> throw CommandException.syntax();
            }
        }
        if ((nx && xx) || (keepTtl && expireAt != Database.NO_EXPIRY)) {
            throw CommandException.syntax();
        }
        Bytes old = get ? string(c, key) : null;
        boolean exists = c.entry(key) != null;
        if ((nx && exists) || (xx && !exists)) {
            return old;
        }
        if (keepTtl) {
            c.replace(key, c.arg(2));
        } else {
            store(c, key, c.arg(2), expireAt);
        }
        return get ? old : Reply.OK;
    }

    /** 파일에는 상대 시간이 아니라 만료 시각을 남겨야 재시작 후에도 남은 시간이 맞는다. */
    private static void store(Call c, Bytes key, Bytes value, long expireAt) {
        c.put(key, value);
        if (expireAt == Database.NO_EXPIRY) {
            c.log(Bytes.of("SET"), key, value);
        } else if (c.engine.inPast(expireAt)) {
            c.delete(key);
            c.log(Bytes.of("DEL"), key);
        } else {
            c.entry(key).expireAt = expireAt;
            c.log(Bytes.of("SET"), key, value, Bytes.of("PXAT"), Bytes.of(Long.toString(expireAt)));
        }
    }

    private static long expireAt(String option, long amount) {
        if (amount <= 0) {
            throw CommandException.invalidExpiry();
        }
        try {
            long millis = option.startsWith("EX") ? Math.multiplyExact(amount, 1000L) : amount;
            return option.endsWith("AT") ? millis : Math.addExact(millis, System.currentTimeMillis());
        } catch (ArithmeticException e) {
            throw CommandException.invalidExpiry();
        }
    }

    private static Object getAndExpire(Call c) {
        Bytes key = c.arg(1);
        Bytes value = string(c, key);
        if (c.count() == 2) {
            return value;
        }
        String option = c.option(2);
        boolean persist = option.equals("PERSIST");
        if (c.count() != (persist ? 3 : 4) || !List.of("PERSIST", "EX", "PX", "EXAT", "PXAT").contains(option)) {
            throw CommandException.syntax();
        }
        long at = persist ? Database.NO_EXPIRY : expireAt(option, c.longArg(3));
        Entry entry = c.entry(key);
        if (entry == null) {
            return null;
        }
        if (!persist) {
            KeyCommands.expireAt(c, key, entry, at);
        } else if (entry.expireAt != Database.NO_EXPIRY) {
            entry.expireAt = Database.NO_EXPIRY;
            c.changed(key);
            c.log(Bytes.of("PERSIST"), key);
        }
        return value;
    }

    private static void requirePairs(Call c) {
        if (c.count() % 2 == 0) {
            throw new CommandException("ERR wrong number of arguments for 'mset' command");
        }
    }

    private static void putAll(Call c) {
        for (int i = 1; i < c.count(); i += 2) {
            c.put(c.arg(i), c.arg(i + 1));
        }
    }

    private static Object increment(Call c, long delta) {
        Bytes old = string(c, c.arg(1));
        long result;
        try {
            result = Math.addExact(old == null ? 0 : Numbers.parseLong(old), delta);
        } catch (ArithmeticException e) {
            throw new CommandException("ERR increment or decrement would overflow");
        }
        c.replace(c.arg(1), Bytes.of(Long.toString(result)));
        return result;
    }
}
