package com.seonmap.engine;

import com.seonmap.engine.Command.Kind;
import com.seonmap.store.Bytes;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

final class ListCommands {

    private ListCommands() {
    }

    static void register(Engine engine) {
        engine.register("LPUSH", -3, Kind.WRITE, c -> push(c, true, true));
        engine.register("RPUSH", -3, Kind.WRITE, c -> push(c, false, true));
        engine.register("LPUSHX", -3, Kind.WRITE, c -> push(c, true, false));
        engine.register("RPUSHX", -3, Kind.WRITE, c -> push(c, false, false));
        engine.register("LPOP", -2, Kind.WRITE, c -> pop(c, true));
        engine.register("RPOP", -2, Kind.WRITE, c -> pop(c, false));
        engine.register("RPOPLPUSH", 3, Kind.WRITE, c -> move(c, false, true));
        engine.register("LMOVE", 5, Kind.WRITE, c -> move(c, left(c, 3), left(c, 4)));
        engine.register("LLEN", 2, Kind.READ, c -> {
            ArrayDeque<Bytes> list = list(c, c.arg(1));
            return list == null ? 0L : (long) list.size();
        });
        engine.register("LRANGE", 4, Kind.READ, c -> {
            long start = c.longArg(2);
            long end = c.longArg(3);
            ArrayDeque<Bytes> list = list(c, c.arg(1));
            int[] range = list == null ? null : Call.range(start, end, list.size());
            return range == null ? List.of() : slice(list, range);
        });
        engine.register("LINDEX", 3, Kind.READ, c -> {
            long index = c.longArg(2);
            ArrayDeque<Bytes> list = list(c, c.arg(1));
            int[] range = list == null ? null : position(index, list.size());
            return range == null ? null : slice(list, range).getFirst();
        });
        engine.register("LTRIM", 4, Kind.WRITE, c -> {
            long start = c.longArg(2);
            long end = c.longArg(3);
            ArrayDeque<Bytes> list = list(c, c.arg(1));
            if (list == null) {
                return Reply.OK;
            }
            int[] range = Call.range(start, end, list.size());
            if (range == null) {
                list.clear();
            } else {
                for (int i = list.size() - 1; i > range[1]; i--) {
                    list.removeLast();
                }
                for (int i = 0; i < range[0]; i++) {
                    list.removeFirst();
                }
            }
            c.changedCollection(c.arg(1), list.size());
            return Reply.OK;
        });
        engine.register("LSET", 4, Kind.WRITE, c -> {
            long index = c.longArg(2);
            ArrayDeque<Bytes> list = list(c, c.arg(1));
            if (list == null) {
                throw new CommandException("ERR no such key");
            }
            int[] range = position(index, list.size());
            if (range == null) {
                throw new CommandException("ERR index out of range");
            }
            List<Bytes> copy = new ArrayList<>(list);
            copy.set(range[0], c.arg(3));
            c.replace(c.arg(1), new ArrayDeque<>(copy));
            return Reply.OK;
        });
        engine.register("LREM", 4, Kind.WRITE, ListCommands::remove);
    }

    private static ArrayDeque<Bytes> list(Call c, Bytes key) {
        return c.value(key, ArrayDeque.class);
    }

    private static boolean left(Call c, int index) {
        return switch (c.option(index)) {
            case "LEFT" -> true;
            case "RIGHT" -> false;
            default -> throw CommandException.syntax();
        };
    }

    private static int[] position(long index, int size) {
        long resolved = index < 0 ? index + size : index;
        return resolved < 0 || resolved >= size ? null : new int[]{(int) resolved, (int) resolved};
    }

    private static List<Bytes> slice(ArrayDeque<Bytes> list, int[] range) {
        return list.stream().skip(range[0]).limit(range[1] - range[0] + 1L).toList();
    }

    private static Object push(Call c, boolean left, boolean create) {
        Bytes key = c.arg(1);
        if (!create && list(c, key) == null) {
            return 0L;
        }
        ArrayDeque<Bytes> list = c.valueOrCreate(key, ArrayDeque.class, () -> new ArrayDeque<Bytes>());
        for (Bytes value : c.argsFrom(2)) {
            add(list, value, left);
        }
        c.changed(key);
        return (long) list.size();
    }

    private static void add(ArrayDeque<Bytes> list, Bytes value, boolean left) {
        if (left) {
            list.addFirst(value);
        } else {
            list.addLast(value);
        }
    }

    private static Object pop(Call c, boolean left) {
        if (c.count() > 3) {
            throw CommandException.syntax();
        }
        boolean single = c.count() == 2;
        long count = single ? 1 : c.longArg(2);
        if (count < 0) {
            throw new CommandException("ERR value is out of range, must be positive");
        }
        ArrayDeque<Bytes> list = list(c, c.arg(1));
        if (list == null) {
            return single ? null : Reply.NullArray.INSTANCE;
        }
        List<Bytes> popped = new ArrayList<>();
        while (popped.size() < count && !list.isEmpty()) {
            popped.add(left ? list.removeFirst() : list.removeLast());
        }
        if (!popped.isEmpty()) {
            c.changedCollection(c.arg(1), list.size());
        }
        return single ? popped.getFirst() : popped;
    }

    private static Object move(Call c, boolean fromLeft, boolean toLeft) {
        Bytes from = c.arg(1);
        Bytes to = c.arg(2);
        ArrayDeque<Bytes> source = list(c, from);
        list(c, to); // 꺼내기 전에 대상의 종류를 먼저 확인한다
        if (source == null) {
            return null;
        }
        Bytes value = fromLeft ? source.removeFirst() : source.removeLast();
        if (from.equals(to)) {
            add(source, value, toLeft);
            c.changed(from);
            return value;
        }
        c.changedCollection(from, source.size());
        add(c.valueOrCreate(to, ArrayDeque.class, () -> new ArrayDeque<Bytes>()), value, toLeft);
        c.changed(to);
        return value;
    }

    private static Object remove(Call c) {
        long count = c.longArg(2);
        ArrayDeque<Bytes> list = list(c, c.arg(1));
        if (list == null) {
            return 0L;
        }
        long limit = count == 0 ? Long.MAX_VALUE : Math.abs(Math.max(count, -Long.MAX_VALUE));
        long removed = 0;
        Iterator<Bytes> items = count < 0 ? list.descendingIterator() : list.iterator();
        List<Bytes> kept = new ArrayList<>(list.size());
        while (items.hasNext()) {
            Bytes item = items.next();
            if (removed < limit && item.equals(c.arg(3))) {
                removed++;
            } else {
                kept.add(item);
            }
        }
        if (removed > 0) {
            c.replace(c.arg(1), new ArrayDeque<>(count < 0 ? kept.reversed() : kept));
            c.changedCollection(c.arg(1), kept.size());
        }
        return removed;
    }
}
