package com.seonmap.store;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;

/** ZSET. 점수 순, 점수가 같으면 바이트 순. */
public final class SortedSet {

    /** edge 는 범위 검색용 경계. -1 은 같은 점수의 맨 앞, 1 은 맨 뒤를 뜻하고 저장된 원소는 항상 0 이다. */
    public record Item(Bytes member, double score, int edge) {
    }

    public record ScoreRange(double min, Boolean isMinExclusive, double max, Boolean isMaxExclusive) {
    }

    private static final Comparator<Item> ORDER = (a, b) -> {
        int byScore = Double.compare(a.score, b.score);
        if (byScore != 0) {
            return byScore;
        }
        if (a.edge != 0 || b.edge != 0) {
            return Integer.compare(a.edge, b.edge);
        }
        return a.member.compareTo(b.member);
    };

    private final Map<Bytes, Double> scores = new HashMap<>();
    private final TreeSet<Item> ordered = new TreeSet<>(ORDER);

    public int size() {
        return scores.size();
    }

    public Double score(Bytes member) {
        return scores.get(member);
    }

    public void put(Bytes member, double score) {
        double normalized = score + 0.0; // -0.0 을 0.0 으로 맞춘다
        Double old = scores.put(member, normalized);
        if (old != null) {
            ordered.remove(new Item(member, old, 0));
        }
        ordered.add(new Item(member, normalized, 0));
    }

    public boolean remove(Bytes member) {
        Double old = scores.remove(member);
        if (old == null) {
            return false;
        }
        ordered.remove(new Item(member, old, 0));
        return true;
    }

    public Collection<Item> items() {
        return Collections.unmodifiableCollection(ordered);
    }

    /** 원본과 이어진 뷰를 돌려준다. */
    public NavigableSet<Item> byScore(ScoreRange range) {
        double min = range.min() + 0.0;
        double max = range.max() + 0.0;
        if (min > max || (min == max && (range.isMinExclusive() || range.isMaxExclusive()))) {
            return Collections.emptyNavigableSet();
        }
        return ordered.subSet(
                new Item(null, min, range.isMinExclusive() ? 1 : -1), true,
                new Item(null, max, range.isMaxExclusive() ? -1 : 1), true);
    }

    public List<Item> byRank(int start, int end, boolean reverse) {
        List<Item> result = new ArrayList<>();
        int index = 0;
        for (Item item : reverse ? ordered.descendingSet() : ordered) {
            if (index > end) {
                break;
            }
            if (index >= start) {
                result.add(item);
            }
            index++;
        }
        return result;
    }

    public Long rank(Bytes member, boolean reverse) {
        Double score = scores.get(member);
        if (score == null) {
            return null;
        }
        Item item = new Item(member, score, 0);
        return (long) (reverse ? ordered.tailSet(item, false) : ordered.headSet(item, false)).size();
    }
}
