package com.seonmap.engine;

import com.seonmap.engine.Command.Kind;
import com.seonmap.store.Bytes;
import com.seonmap.store.SortedSet;
import com.seonmap.store.SortedSet.Item;
import com.seonmap.store.SortedSet.ScoreRange;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

final class SortedSetCommands {

    private SortedSetCommands() {
    }

    static void register(Engine engine) {
        engine.register("ZADD", -4, Kind.WRITE, SortedSetCommands::add);
        engine.register("ZINCRBY", 4, Kind.WRITE, c -> {
            double delta = c.doubleArg(2);
            Double old = read(c).score(c.arg(3));
            double score = sum(old, delta);
            put(c, c.arg(3), score);
            return score;
        });
        engine.register("ZREM", -3, Kind.WRITE, c -> removeAll(c, c.argsFrom(2)));
        engine.register("ZSCORE", 3, Kind.READ, c -> read(c).score(c.arg(2)));
        engine.register("ZMSCORE", -3, Kind.READ, c -> {
            SortedSet set = read(c);
            List<Object> scores = new ArrayList<>();
            c.argsFrom(2).forEach(member -> scores.add(set.score(member)));
            return scores;
        });
        engine.register("ZCARD", 2, Kind.READ, c -> (long) read(c).size());
        engine.register("ZCOUNT", 4, Kind.READ, c -> (long) read(c).byScore(scores(c, 2, 3)).size());
        engine.register("ZRANK", 3, Kind.READ, c -> read(c).rank(c.arg(2), false));
        engine.register("ZREVRANK", 3, Kind.READ, c -> read(c).rank(c.arg(2), true));

        engine.register("ZRANGE", -4, Kind.READ, c -> range(c, false, false));
        engine.register("ZREVRANGE", -4, Kind.READ, c -> range(c, false, true));
        engine.register("ZRANGEBYSCORE", -4, Kind.READ, c -> range(c, true, false));
        engine.register("ZREVRANGEBYSCORE", -4, Kind.READ, c -> range(c, true, true));

        engine.register("ZREMRANGEBYSCORE", 4, Kind.WRITE,
                c -> removeAll(c, members(read(c).byScore(scores(c, 2, 3)))));
        engine.register("ZREMRANGEBYRANK", 4, Kind.WRITE, c -> {
            SortedSet set = read(c);
            int[] range = Call.range(c.longArg(2), c.longArg(3), set.size());
            return range == null ? 0L : removeAll(c, members(set.byRank(range[0], range[1], false)));
        });
        engine.register("ZPOPMIN", -2, Kind.WRITE, c -> pop(c, false));
        engine.register("ZPOPMAX", -2, Kind.WRITE, c -> pop(c, true));
        engine.register("ZSCAN", -3, Kind.READ, c -> {
            ScanOptions options = ScanOptions.parse(c, 2);
            List<Object> flat = new ArrayList<>();
            for (Item item : read(c).items()) {
                if (options.accepts(item.member())) {
                    flat.add(item.member());
                    flat.add(Numbers.format(item.score()));
                }
            }
            return options.page(flat);
        });
    }

    /** 키가 없으면 빈 zset. 여기에 추가해도 저장되지 않는다. */
    private static SortedSet read(Call c) {
        SortedSet set = c.value(c.arg(1), SortedSet.class);
        return set == null ? new SortedSet() : set;
    }

    private static void put(Call c, Bytes member, double score) {
        SortedSet set = c.valueOrCreate(c.arg(1), SortedSet.class, SortedSet::new);
        set.put(member, score);
        c.changed(c.arg(1));
    }

    private static List<Bytes> members(Collection<Item> items) {
        return items.stream().map(Item::member).toList();
    }

    private static double sum(Double old, double delta) {
        double score = (old == null ? 0 : old) + delta;
        if (Double.isNaN(score)) {
            throw new CommandException("ERR resulting score is not a number (NaN)");
        }
        return score;
    }

    private static Object add(Call c) {
        boolean nx = false;
        boolean xx = false;
        boolean gt = false;
        boolean lt = false;
        boolean countChanged = false;
        boolean increment = false;
        int first = 2;
        options:
        for (; first < c.count(); first++) {
            switch (c.option(first)) {
                case "NX" -> nx = true;
                case "XX" -> xx = true;
                case "GT" -> gt = true;
                case "LT" -> lt = true;
                case "CH" -> countChanged = true;
                case "INCR" -> increment = true;
                default -> {
                    break options;
                }
            }
        }
        int rest = c.count() - first;
        if (rest == 0 || rest % 2 != 0) {
            throw CommandException.syntax();
        }
        if ((nx && (xx || gt || lt)) || (gt && lt)) {
            throw new CommandException("ERR GT, LT, and/or NX options at the same time are not compatible");
        }
        if (increment && rest != 2) {
            throw new CommandException("ERR INCR option supports a single increment-element pair");
        }
        // 중간에 실패해 일부만 들어가지 않도록 점수를 먼저 모두 해석한다
        double[] scores = new double[rest / 2];
        for (int i = 0; i < scores.length; i++) {
            scores[i] = c.doubleArg(first + i * 2);
        }

        long added = 0;
        long updated = 0;
        Double incremented = null;
        for (int i = 0; i < scores.length; i++) {
            Bytes member = c.arg(first + i * 2 + 1);
            Double old = read(c).score(member);
            double score = increment ? sum(old, scores[i]) : scores[i];
            if (old == null ? xx : nx || (gt && score <= old) || (lt && score >= old)) {
                continue;
            }
            incremented = score;
            if (old == null) {
                added++;
            } else if (old != score) {
                updated++;
            } else {
                continue;
            }
            put(c, member, score);
        }
        if (increment) {
            return incremented;
        }
        return countChanged ? added + updated : added;
    }

    private static long removeAll(Call c, List<Bytes> members) {
        SortedSet set = read(c);
        long removed = members.stream().filter(set::remove).count();
        if (removed > 0) {
            c.changedCollection(c.arg(1), set.size());
        }
        return removed;
    }

    private static ScoreRange scores(Call c, int minIndex, int maxIndex) {
        String min = c.arg(minIndex).toString();
        String max = c.arg(maxIndex).toString();
        boolean minExclusive = min.startsWith("(");
        boolean maxExclusive = max.startsWith("(");
        try {
            return new ScoreRange(
                    Numbers.parseDouble(minExclusive ? min.substring(1) : min), minExclusive,
                    Numbers.parseDouble(maxExclusive ? max.substring(1) : max), maxExclusive);
        } catch (CommandException e) {
            throw new CommandException("ERR min or max is not a float");
        }
    }

    private static Object range(Call c, boolean byScore, boolean reverse) {
        boolean withScores = false;
        long offset = 0;
        long limit = -1;
        boolean limited = false;
        boolean unified = c.option(0).equals("ZRANGE");
        for (int i = 4; i < c.count(); i++) {
            switch (c.option(i)) {
                case "WITHSCORES" -> withScores = true;
                case "LIMIT" -> {
                    offset = c.longArg(++i);
                    limit = c.longArg(++i);
                    limited = true;
                }
                case "BYSCORE" -> {
                    requireOption(unified);
                    byScore = true;
                }
                case "REV" -> {
                    requireOption(unified);
                    reverse = true;
                }
                default -> throw CommandException.syntax();
            }
        }
        if (limited && !byScore) {
            throw CommandException.syntax();
        }
        SortedSet set = read(c);
        List<Item> items;
        if (byScore) {
            // 역순 조회는 인자도 max, min 순서로 온다
            var found = set.byScore(reverse ? scores(c, 3, 2) : scores(c, 2, 3));
            items = offset < 0 ? List.of() : (reverse ? found.descendingSet() : found).stream()
                    .skip(offset).limit(limit < 0 ? Long.MAX_VALUE : limit).toList();
        } else {
            int[] range = Call.range(c.longArg(2), c.longArg(3), set.size());
            items = range == null ? List.of() : set.byRank(range[0], range[1], reverse);
        }
        return withScores ? scored(c, items) : members(items);
    }

    private static void requireOption(boolean allowed) {
        if (!allowed) {
            throw CommandException.syntax();
        }
    }

    /** RESP2 는 원소와 점수를 한 줄로 늘어놓고 RESP3 는 쌍으로 묶는다. */
    private static List<Object> scored(Call c, List<Item> items) {
        List<Object> result = new ArrayList<>();
        for (Item item : items) {
            if (c.client.protocol == 3) {
                result.add(List.of(item.member(), item.score()));
            } else {
                result.add(item.member());
                result.add(item.score());
            }
        }
        return result;
    }

    private static Object pop(Call c, boolean max) {
        if (c.count() > 3) {
            throw CommandException.syntax();
        }
        long count = c.count() == 3 ? c.longArg(2) : 1;
        if (count < 0) {
            throw new CommandException("ERR value is out of range, must be positive");
        }
        List<Item> items = count == 0 ? List.of()
                : read(c).byRank(0, (int) Math.min(count, Integer.MAX_VALUE) - 1, max);
        removeAll(c, members(items));
        if (c.count() == 2 && !items.isEmpty()) {
            return List.of(items.getFirst().member(), items.getFirst().score());
        }
        return scored(c, items);
    }
}
