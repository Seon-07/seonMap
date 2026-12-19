package com.seonmap.engine;

import com.seonmap.store.Bytes;
import com.seonmap.store.Database;
import com.seonmap.store.Database.Entry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/** 명령 한 번의 실행 문맥. 엔진 락을 잡은 상태에서만 쓴다. */
final class Call {

    final Engine engine;
    final Client client;
    final Database db;
    final Bytes[] args;

    private Boolean isChanged = false;
    private List<Bytes[]> logged;

    Call(Engine engine, Client client, Bytes[] args) {
        this.engine = engine;
        this.client = client;
        this.db = engine.database(client.database);
        this.args = args;
    }

    int count() {
        return args.length;
    }

    Bytes arg(int index) {
        if (index >= args.length) {
            throw CommandException.syntax();
        }
        return args[index];
    }

    String option(int index) {
        return arg(index).toString().toUpperCase(Locale.ROOT);
    }

    long longArg(int index) {
        return Numbers.parseLong(arg(index));
    }

    double doubleArg(int index) {
        return Numbers.parseDouble(arg(index).toString());
    }

    List<Bytes> argsFrom(int index) {
        return Arrays.asList(args).subList(index, args.length);
    }

    Entry entry(Bytes key) {
        return engine.lookup(db, key);
    }

    /** 키가 없으면 null, 다른 종류의 값이면 WRONGTYPE. */
    <T> T value(Bytes key, Class<?> type) {
        Entry entry = entry(key);
        if (entry == null) {
            return null;
        }
        if (!type.isInstance(entry.value)) {
            throw new CommandException("WRONGTYPE Operation against a key holding the wrong kind of value");
        }
        @SuppressWarnings("unchecked")
        T value = (T) entry.value;
        return value;
    }

    <T> T valueOrCreate(Bytes key, Class<?> type, Supplier<T> factory) {
        T value = value(key, type);
        if (value == null) {
            value = factory.get();
            db.entries.put(key, new Entry(value));
        }
        return value;
    }

    /** 값을 통째로 바꾼다. 남은 만료 시간은 지워진다. */
    void put(Bytes key, Object value) {
        db.entries.put(key, new Entry(value));
        changed(key);
    }

    /** 값만 바꾸고 만료 시간은 유지한다. */
    void replace(Bytes key, Object value) {
        Entry entry = entry(key);
        if (entry == null) {
            db.entries.put(key, new Entry(value));
        } else {
            entry.value = value;
        }
        changed(key);
    }

    boolean delete(Bytes key) {
        if (entry(key) == null) {
            return false;
        }
        db.entries.remove(key);
        changed(key);
        return true;
    }

    /** 컬렉션을 바꾼 뒤 호출. 비었으면 키도 지운다. */
    void changedCollection(Bytes key, int remaining) {
        if (remaining == 0) {
            db.entries.remove(key);
        }
        changed(key);
    }

    void changed(Bytes key) {
        isChanged = true;
        engine.touch(db, key);
    }

    void changedAll() {
        isChanged = true;
    }

    /** 파일에는 받은 명령 대신 이 명령을 남긴다. 다시 실행하면 결과가 달라지는 명령에 쓴다. */
    void log(Bytes... command) {
        if (logged == null) {
            logged = new ArrayList<>();
        }
        logged.add(command);
    }

    List<Bytes[]> commandsToLog() {
        if (!isChanged) {
            return List.of();
        }
        return logged != null ? logged : List.<Bytes[]>of(args);
    }

    /** 음수 위치를 풀고 범위를 맞춘다. 겹치는 구간이 없으면 null. */
    static int[] range(long start, long end, int size) {
        long from = Math.max(0, start < 0 ? start + size : start);
        long to = Math.min(size - 1L, end < 0 ? end + size : end);
        return from > to ? null : new int[]{(int) from, (int) to};
    }
}
