package com.seonmap.store;

import com.seonmap.engine.Client;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** 번호 하나에 해당하는 저장 공간. 모든 접근은 엔진 락 안에서만 한다. */
public final class Database {

    public static final long NO_EXPIRY = -1;

    /** value 는 Bytes(string), ArrayDeque(list), LinkedHashMap(hash), LinkedHashSet(set), SortedSet(zset) 중 하나. */
    public static final class Entry {
        public Object value;
        public long expireAt = NO_EXPIRY;

        public Entry(Object value) {
            this.value = value;
        }
    }

    public final int index;
    public final Map<Bytes, Entry> entries = new HashMap<>();
    public final Map<Bytes, Set<Client>> watchers = new HashMap<>();

    public Database(int index) {
        this.index = index;
    }
}
