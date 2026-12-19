package com.seonmap.engine;

import com.seonmap.net.RespReader;
import com.seonmap.persist.AppendLog;
import com.seonmap.store.Bytes;
import com.seonmap.store.Database;
import com.seonmap.store.Database.Entry;
import com.seonmap.store.Glob;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.System.Logger.Level;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/** 명령 실행기. 락 하나로 명령을 한 번에 하나씩 실행하므로 명령 하나와 EXEC 묶음은 원자적이다. */
public final class Engine implements AutoCloseable {

    private static final System.Logger LOGGER = System.getLogger("com.seonmap");
    private static final int DATABASES = 16;

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Command> commands = new HashMap<>();
    private final Database[] databases = new Database[DATABASES];
    private final Map<Bytes, Set<Client>> channels = new HashMap<>();
    private final Map<Bytes, Set<Client>> patterns = new HashMap<>();
    private final List<AppendLog.Record> pending = new ArrayList<>();
    private final byte[] password;

    private AppendLog log;
    private Boolean isLoading = false;
    private Boolean isClosed = false;

    public Engine(String password) {
        this.password = password == null || password.isEmpty() ? null : password.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < DATABASES; i++) {
            databases[i] = new Database(i);
        }
        ConnectionCommands.register(this);
        KeyCommands.register(this);
        StringCommands.register(this);
        ListCommands.register(this);
        HashCommands.register(this);
        SetCommands.register(this);
        SortedSetCommands.register(this);
        PubSubCommands.register(this);
    }

    void register(String name, int arity, Command.Kind kind, Command.Handler handler) {
        commands.put(name, new Command(arity, kind, handler));
    }

    public boolean passwordRequired() {
        return password != null;
    }

    boolean passwordMatches(Bytes user, Bytes candidate) {
        return password != null
                && (user == null || user.toString().equals("default"))
                && MessageDigest.isEqual(password, candidate.array());
    }

    Database database(int index) {
        return databases[index];
    }

    Database[] databases() {
        return databases;
    }

    // ---- 실행 ----

    public Object execute(Client client, Bytes[] args) {
        lock.lock();
        try {
            if (isClosed) {
                return new Reply.Failure("ERR server is shutting down");
            }
            Object reply;
            try {
                reply = dispatch(client, args);
            } catch (CommandException e) {
                reply = new Reply.Failure(e.getMessage());
            } catch (RuntimeException e) {
                LOGGER.log(Level.ERROR, "명령 처리 중 예상하지 못한 오류: " + args[0], e);
                reply = new Reply.Failure("ERR internal error");
            }
            return flushPending() ? reply : persistenceFailure();
        } finally {
            lock.unlock();
        }
    }

    private Object dispatch(Client client, Bytes[] args) {
        Command command;
        try {
            command = resolve(client, args);
        } catch (CommandException e) {
            client.transactionBroken |= client.inTransaction;
            throw e;
        }
        if (!client.inTransaction || command.kind() == Command.Kind.TRANSACTION) {
            return run(client, command, args);
        }
        if (command.kind() == Command.Kind.SESSION || command.kind() == Command.Kind.PUBLIC) {
            client.transactionBroken = true;
            throw new CommandException("ERR Command not allowed inside a transaction");
        }
        client.queued.add(args);
        return Reply.QUEUED;
    }

    private Command resolve(Client client, Bytes[] args) {
        String name = args[0].toString().toUpperCase(Locale.ROOT);
        Command command = commands.get(name);
        if (!client.authenticated && (command == null || command.kind() != Command.Kind.PUBLIC)) {
            throw new CommandException("NOAUTH Authentication required.");
        }
        if (command == null) {
            String shown = name.length() > 64 ? name.substring(0, 64) : name;
            throw new CommandException("ERR unknown command '" + shown + "' (not supported by seonMap)");
        }
        if (!command.accepts(args.length)) {
            throw new CommandException("ERR wrong number of arguments for '"
                    + name.toLowerCase(Locale.ROOT) + "' command");
        }
        if (command.kind() == Command.Kind.WRITE && log != null && log.failed()) {
            throw new CommandException(persistenceFailure().message());
        }
        return command;
    }

    private Object run(Client client, Command command, Bytes[] args) {
        Call call = new Call(this, client, args);
        Object reply = command.handler().run(call);
        if (log != null) {
            for (Bytes[] logged : call.commandsToLog()) {
                pending.add(new AppendLog.Record(call.db.index, logged));
            }
        }
        return reply;
    }

    Object executeTransaction(Client client) {
        if (!client.inTransaction) {
            throw new CommandException("ERR EXEC without MULTI");
        }
        // 지켜보던 키가 그사이 만료됐는지도 확인한다
        client.watched.forEach((db, keys) -> keys.forEach(key -> lookup(db, key)));
        boolean broken = client.transactionBroken;
        boolean conflict = client.watchedKeyChanged;
        List<Bytes[]> queued = List.copyOf(client.queued);
        client.endTransaction();
        if (broken) {
            throw new CommandException("EXECABORT Transaction discarded because of previous errors.");
        }
        if (conflict) {
            return Reply.NullArray.INSTANCE;
        }
        List<Object> replies = new ArrayList<>(queued.size());
        for (Bytes[] args : queued) {
            try {
                replies.add(run(client, resolve(client, args), args));
            } catch (CommandException e) {
                replies.add(new Reply.Failure(e.getMessage()));
            }
        }
        return replies;
    }

    private static Reply.Failure persistenceFailure() {
        return new Reply.Failure("MISCONF seonMap cannot write to its data file. Writes are disabled until it recovers.");
    }

    private boolean flushPending() {
        if (pending.isEmpty()) {
            return true;
        }
        try {
            return log.append(pending);
        } finally {
            pending.clear();
        }
    }

    // ---- 키 ----

    /** 만료된 키는 지우고 null 을 돌려준다. 파일에서 복구하는 동안에는 만료시키지 않는다. */
    Entry lookup(Database db, Bytes key) {
        Entry entry = db.entries.get(key);
        if (entry == null || !expired(entry)) {
            return entry;
        }
        db.entries.remove(key);
        touch(db, key);
        logExpired(db, key);
        return null;
    }

    boolean expired(Entry entry) {
        return entry.expireAt != Database.NO_EXPIRY && inPast(entry.expireAt);
    }

    /** 복구 중에는 뒤따르는 명령이 원래와 같은 상태를 봐야 하므로 지난 시각도 만료로 보지 않는다. */
    boolean inPast(long expireAt) {
        return !isLoading && expireAt <= System.currentTimeMillis();
    }

    private void logExpired(Database db, Bytes key) {
        if (log != null) {
            pending.add(new AppendLog.Record(db.index, new Bytes[]{Bytes.of("DEL"), key}));
        }
    }

    void touch(Database db, Bytes key) {
        Set<Client> clients = db.watchers.get(key);
        if (clients != null) {
            clients.forEach(client -> client.watchedKeyChanged = true);
        }
    }

    void flush(Database db) {
        db.entries.clear();
        db.watchers.values().forEach(clients -> clients.forEach(client -> client.watchedKeyChanged = true));
    }

    // ---- 구독 ----

    void subscribe(Client client, Bytes name, boolean pattern) {
        (pattern ? client.patterns : client.channels).add(name);
        (pattern ? patterns : channels).computeIfAbsent(name, n -> new LinkedHashSet<>()).add(client);
    }

    void unsubscribe(Client client, Bytes name, boolean pattern) {
        (pattern ? client.patterns : client.channels).remove(name);
        Map<Bytes, Set<Client>> registry = pattern ? patterns : channels;
        Set<Client> clients = registry.get(name);
        if (clients != null) {
            clients.remove(client);
            if (clients.isEmpty()) {
                registry.remove(name);
            }
        }
    }

    long publish(Bytes channel, Bytes message) {
        long receivers = 0;
        for (Client client : channels.getOrDefault(channel, Set.of())) {
            client.push(new Reply.Push(List.of("message", channel, message)));
            receivers++;
        }
        for (Map.Entry<Bytes, Set<Client>> entry : patterns.entrySet()) {
            if (Glob.matches(entry.getKey(), channel)) {
                for (Client client : entry.getValue()) {
                    client.push(new Reply.Push(List.of("pmessage", entry.getKey(), channel, message)));
                    receivers++;
                }
            }
        }
        return receivers;
    }

    void reset(Client client) {
        client.endTransaction();
        List.copyOf(client.channels).forEach(name -> unsubscribe(client, name, false));
        List.copyOf(client.patterns).forEach(name -> unsubscribe(client, name, true));
    }

    public void disconnect(Client client) {
        lock.lock();
        try {
            reset(client);
        } finally {
            lock.unlock();
        }
    }

    // ---- 파일 ----

    /** 파일을 읽어 복구하고 기록을 시작한다. */
    public void open(Path file) throws IOException {
        lock.lock();
        try {
            AppendLog opened = new AppendLog(file);
            try {
                if (Files.exists(file)) {
                    load(file);
                }
                opened.rewrite(databases);
            } catch (IOException | RuntimeException e) {
                opened.close();
                throw e;
            }
            log = opened;
        } finally {
            lock.unlock();
        }
    }

    private void load(Path file) throws IOException {
        Client loader = new Client(0) {
            @Override
            protected void push(Object message) {
                // 복구 중에는 받을 사람이 없다
            }
        };
        loader.authenticated = true;
        isLoading = true;
        try (InputStream in = Files.newInputStream(file)) {
            RespReader reader = new RespReader(in);
            List<Bytes[]> transaction = null;
            Bytes[] args;
            while ((args = reader.read()) != null) {
                String name = args.length == 0 ? "" : args[0].toString();
                if (name.equals("MULTI")) {
                    transaction = new ArrayList<>();
                } else if (name.equals("EXEC") && transaction != null) {
                    for (Bytes[] item : transaction) {
                        replay(loader, item, file);
                    }
                    transaction = null;
                } else if (transaction != null) {
                    transaction.add(args);
                } else {
                    replay(loader, args, file);
                }
            }
            if (transaction != null) {
                LOGGER.log(Level.WARNING, "seonMap 파일 끝의 덜 쓰인 묶음을 버립니다: " + file);
            }
        } catch (EOFException e) {
            LOGGER.log(Level.WARNING, "seonMap 파일 끝의 덜 쓰인 명령을 버립니다: " + file);
        } catch (RespReader.ProtocolException e) {
            throw new IOException("seonMap 파일이 손상되어 열 수 없습니다: " + file + " (" + e.getMessage() + ")", e);
        } finally {
            isLoading = false;
        }
        for (Database db : databases) {
            db.entries.values().removeIf(this::expired);
        }
    }

    private void replay(Client loader, Bytes[] args, Path file) throws IOException {
        try {
            run(loader, resolve(loader, args), args);
        } catch (RuntimeException e) {
            throw new IOException("seonMap 파일의 명령을 복구할 수 없습니다: " + file + " (" + e.getMessage() + ")", e);
        }
    }

    /** 1초마다 호출. 만료된 키를 지우고, 파일을 디스크에 내리고, 커진 파일을 줄인다. */
    public void maintain() {
        AppendLog current;
        lock.lock();
        try {
            if (isClosed) {
                return;
            }
            for (Database db : databases) {
                db.entries.entrySet().removeIf(item -> {
                    if (!expired(item.getValue())) {
                        return false;
                    }
                    touch(db, item.getKey());
                    logExpired(db, item.getKey());
                    return true;
                });
            }
            flushPending();
            current = log;
            if (current != null && current.needsRewrite()) {
                rewrite(current);
            }
        } finally {
            lock.unlock();
        }
        if (current != null) {
            current.sync(); // 디스크를 기다리는 동안 명령을 막지 않도록 락 밖에서 한다
        }
    }

    private void rewrite(AppendLog target) {
        try {
            target.rewrite(databases);
        } catch (IOException e) {
            LOGGER.log(Level.ERROR, "seonMap 파일을 다시 쓰지 못했습니다", e);
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (isClosed) {
                return;
            }
            isClosed = true;
            if (log != null) {
                if (log.failed()) {
                    rewrite(log);
                }
                log.close();
            }
        } finally {
            lock.unlock();
        }
    }
}
