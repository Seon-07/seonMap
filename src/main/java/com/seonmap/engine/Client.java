package com.seonmap.engine;

import com.seonmap.store.Bytes;
import com.seonmap.store.Database;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 연결 하나의 상태. 엔진 락 안에서만 바꾼다. */
public abstract class Client {

    public final long id;
    public volatile int protocol = 2;
    public volatile boolean authenticated;
    /** 응답을 보낸 뒤 연결을 닫는다. */
    public volatile boolean closing;
    String name = "";
    int database;

    boolean inTransaction;
    boolean transactionBroken;
    final List<Bytes[]> queued = new ArrayList<>();
    final Map<Database, Set<Bytes>> watched = new HashMap<>();
    boolean watchedKeyChanged;

    final Set<Bytes> channels = new LinkedHashSet<>();
    final Set<Bytes> patterns = new LinkedHashSet<>();

    protected Client(long id) {
        this.id = id;
    }

    /** 응답과 별개로 보내는 메시지. 호출한 쪽을 막으면 안 된다. */
    protected abstract void push(Object message);

    void watch(Database db, Bytes key) {
        watched.computeIfAbsent(db, d -> new HashSet<>()).add(key);
        db.watchers.computeIfAbsent(key, k -> new HashSet<>()).add(this);
    }

    void unwatch() {
        watched.forEach((db, keys) -> {
            for (Bytes key : keys) {
                Set<Client> clients = db.watchers.get(key);
                if (clients != null) {
                    clients.remove(this);
                    if (clients.isEmpty()) {
                        db.watchers.remove(key);
                    }
                }
            }
        });
        watched.clear();
        watchedKeyChanged = false;
    }

    void endTransaction() {
        inTransaction = false;
        transactionBroken = false;
        queued.clear();
        unwatch();
    }
}
