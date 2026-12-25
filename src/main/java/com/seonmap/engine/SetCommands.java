package com.seonmap.engine;

import com.seonmap.engine.Command.Kind;
import com.seonmap.store.Bytes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

final class SetCommands {

    private static final int MAX_RANDOM = 1_000_000;
    private static final int LOG_CHUNK = 1000;

    private enum Operation { INTERSECT, UNION, DIFFERENCE }

    private SetCommands() {
    }

    static void register(Engine engine) {
        engine.register("SADD", -3, Kind.WRITE, c -> {
            Set<Bytes> set = c.valueOrCreate(c.arg(1), LinkedHashSet.class, () -> new LinkedHashSet<Bytes>());
            long added = c.argsFrom(2).stream().filter(set::add).count();
            if (added > 0) {
                c.changed(c.arg(1));
            }
            return added;
        });
        engine.register("SREM", -3, Kind.WRITE, c -> {
            Set<Bytes> set = read(c, c.arg(1));
            long removed = 0;
            for (Bytes member : c.argsFrom(2)) {
                if (set.contains(member)) {
                    set.remove(member);
                    removed++;
                }
            }
            if (removed > 0) {
                c.changedCollection(c.arg(1), set.size());
            }
            return removed;
        });
        engine.register("SMEMBERS", 2, Kind.READ, c -> new Reply.Members(List.copyOf(read(c, c.arg(1)))));
        engine.register("SCARD", 2, Kind.READ, c -> (long) read(c, c.arg(1)).size());
        engine.register("SISMEMBER", 3, Kind.READ, c -> read(c, c.arg(1)).contains(c.arg(2)) ? 1L : 0L);
        engine.register("SMISMEMBER", -3, Kind.READ, c -> {
            Set<Bytes> set = read(c, c.arg(1));
            return c.argsFrom(2).stream().map(member -> set.contains(member) ? 1L : 0L).toList();
        });
        engine.register("SMOVE", 4, Kind.WRITE, SetCommands::move);
        engine.register("SPOP", -2, Kind.WRITE, SetCommands::pop);
        engine.register("SRANDMEMBER", -2, Kind.READ, SetCommands::random);
        engine.register("SSCAN", -3, Kind.READ, c -> {
            ScanOptions options = ScanOptions.parse(c, 2);
            return options.page(read(c, c.arg(1)).stream().filter(options::accepts).toList());
        });

        engine.register("SINTER", -2, Kind.READ, c -> members(c, Operation.INTERSECT));
        engine.register("SUNION", -2, Kind.READ, c -> members(c, Operation.UNION));
        engine.register("SDIFF", -2, Kind.READ, c -> members(c, Operation.DIFFERENCE));
        engine.register("SINTERSTORE", -3, Kind.WRITE, c -> store(c, Operation.INTERSECT));
        engine.register("SUNIONSTORE", -3, Kind.WRITE, c -> store(c, Operation.UNION));
        engine.register("SDIFFSTORE", -3, Kind.WRITE, c -> store(c, Operation.DIFFERENCE));
    }

    /** 키가 없으면 빈 set. 추가에는 쓰지 않는다. */
    private static Set<Bytes> read(Call c, Bytes key) {
        Set<Bytes> set = c.value(key, LinkedHashSet.class);
        return set == null ? Set.of() : set;
    }

    private static Object move(Call c) {
        Set<Bytes> source = read(c, c.arg(1));
        Set<Bytes> target = read(c, c.arg(2));
        Bytes member = c.arg(3);
        if (!source.contains(member)) {
            return 0L;
        }
        if (source != target) {
            source.remove(member);
            c.changedCollection(c.arg(1), source.size());
            Set<Bytes> set = c.valueOrCreate(c.arg(2), LinkedHashSet.class, () -> new LinkedHashSet<Bytes>());
            set.add(member);
            c.changed(c.arg(2));
        }
        return 1L;
    }

    private static Object pop(Call c) {
        if (c.count() > 3) {
            throw CommandException.syntax();
        }
        boolean single = c.count() == 2;
        long count = single ? 1 : c.longArg(2);
        if (count < 0) {
            throw new CommandException("ERR value is out of range, must be positive");
        }
        Set<Bytes> set = read(c, c.arg(1));
        List<Bytes> picked = pick(set, count);
        if (!picked.isEmpty()) {
            picked.forEach(set::remove);
            c.changedCollection(c.arg(1), set.size());
            // 한 명령으로 남기면 파일을 읽을 때의 인자 수 한도를 넘을 수 있다
            for (int from = 0; from < picked.size(); from += LOG_CHUNK) {
                List<Bytes> logged = new ArrayList<>(List.of(Bytes.of("SREM"), c.arg(1)));
                logged.addAll(picked.subList(from, Math.min(from + LOG_CHUNK, picked.size())));
                c.log(logged.toArray(new Bytes[0]));
            }
        }
        if (single) {
            return picked.isEmpty() ? null : picked.getFirst();
        }
        return new Reply.Members(picked);
    }

    private static Object random(Call c) {
        if (c.count() > 3) {
            throw CommandException.syntax();
        }
        Set<Bytes> set = read(c, c.arg(1));
        if (c.count() == 2) {
            return set.isEmpty() ? null : pick(set, 1).getFirst();
        }
        long count = c.longArg(2);
        if (count >= 0) {
            return pick(set, count);
        }
        // 음수는 중복을 허용해 정확히 그 개수만큼 뽑는다
        if (count < -MAX_RANDOM) {
            throw new CommandException("ERR value is out of range");
        }
        List<Bytes> all = List.copyOf(set);
        List<Bytes> result = new ArrayList<>();
        for (long i = count; i < 0 && !all.isEmpty(); i++) {
            result.add(all.get(ThreadLocalRandom.current().nextInt(all.size())));
        }
        return result;
    }

    private static List<Bytes> pick(Set<Bytes> set, long count) {
        List<Bytes> all = new ArrayList<>(set);
        int size = (int) Math.min(count, all.size());
        for (int i = 0; i < size; i++) {
            Collections.swap(all, i, ThreadLocalRandom.current().nextInt(i, all.size()));
        }
        return List.copyOf(all.subList(0, size));
    }

    private static Object members(Call c, Operation operation) {
        return new Reply.Members(combine(c, 1, operation));
    }

    private static Object store(Call c, Operation operation) {
        Set<Bytes> result = combine(c, 2, operation);
        if (result.isEmpty()) {
            c.delete(c.arg(1));
        } else {
            c.put(c.arg(1), result);
        }
        return (long) result.size();
    }

    private static Set<Bytes> combine(Call c, int firstKey, Operation operation) {
        List<Set<Bytes>> sets = c.argsFrom(firstKey).stream().map(key -> read(c, key)).toList();
        Set<Bytes> result = new LinkedHashSet<>(sets.getFirst());
        for (Set<Bytes> other : sets.subList(1, sets.size())) {
            switch (operation) {
                case INTERSECT -> result.retainAll(other);
                case UNION -> result.addAll(other);
                case DIFFERENCE -> other.forEach(result::remove);
            }
        }
        return result;
    }
}
