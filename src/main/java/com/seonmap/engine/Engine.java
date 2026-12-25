package com.seonmap.engine;

import com.seonmap.net.RespReader;
import com.seonmap.persist.AppendLog;
import com.seonmap.store.Bytes;
import com.seonmap.store.Database;
import com.seonmap.store.Database.Entry;
import com.seonmap.store.Glob;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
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

    private boolean hasPendingWrite = false;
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
            } catch (Error e) {
                flushPending(); // 묶음에서 먼저 실행된 쓰기를 다음 명령의 결과와 섞지 않는다
                throw e;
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
        try {
            Object reply = command.handler().run(call);
            if (log != null) {
                for (Bytes[] logged : call.commandsToLog()) {
                    pending.add(new AppendLog.Record(call.db.index, logged));
                    hasPendingWrite = true;
                }
            }
            return reply;
        } catch (CommandException e) {
            throw e;
        } catch (RuntimeException | Error e) {
            if (log != null && command.kind() == Command.Kind.WRITE) {
                log.invalidate(); // 값만 바뀌고 기록은 남지 않았을 수 있다
            }
            throw e;
        }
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

    /** 값을 바꾼 명령을 기록하지 못했으면 false. 만료된 키를 지운 기록만 실패했으면 명령의 실패가 아니다. */
    private boolean flushPending() {
        if (pending.isEmpty()) {
            return true;
        }
        try {
            return log.append(pending) || !hasPendingWrite;
        } finally {
            pending.clear();
            hasPendingWrite = false;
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

    /**
     * @param completed 앞에서부터 끝까지 실행한 명령 수. 묶음은 하나로 센다
     * @param end       그 명령들이 끝나는 위치
     * @param damage    그다음을 실행할 수 없는 원인. 파일이 끝났거나 덜 쓰인 채 끝났으면 null
     */
    private record Replayed(long completed, long end, Exception damage) {
    }

    /** 파일의 from 부터 to 앞까지. */
    private static final class Section extends FilterInputStream {
        private long left;

        Section(Path file, long from, long to) throws IOException {
            super(Files.newInputStream(file));
            in.skipNBytes(from);
            left = to - from;
        }

        @Override
        public int read() throws IOException {
            int b = left > 0 ? super.read() : -1;
            left -= b < 0 ? 0 : 1;
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int size) throws IOException {
            int count = left > 0 ? super.read(buffer, offset, (int) Math.min(size, left)) : -1;
            left -= Math.max(count, 0);
            return count;
        }
    }

    public void open(Path file) throws IOException {
        open(file, false);
    }

    /** 파일을 읽어 복구하고 기록을 시작한다. recover 면 파일이 손상돼도 그 앞까지만 살려서 연다. */
    public void open(Path file, boolean recover) throws IOException {
        lock.lock();
        try {
            AppendLog opened = new AppendLog(file);
            try {
                if (Files.exists(file)) {
                    load(file, opened, recover);
                }
                opened.rewrite(databases);
            } catch (Throwable e) {
                opened.close();
                throw e;
            }
            log = opened;
        } finally {
            lock.unlock();
        }
    }

    private void load(Path file, AppendLog opened, boolean recover) throws IOException {
        long length = contentLength(file);
        long zeros = Files.size(file) - length;
        if (zeros > 0) {
            LOGGER.log(Level.WARNING, "seonMap 파일 끝에 채워진 0 을 버립니다: " + file + " (" + zeros + "바이트)");
        }
        isLoading = true;
        try {
            Replayed replayed = replay(file, length, Long.MAX_VALUE);
            if (replayed.damage() != null) {
                String reason = file + " (" + replayed.damage().getMessage() + ")";
                if (!recover) {
                    throw new IOException("seonMap 파일이 손상되어 열 수 없습니다: " + reason
                            + ". seonmap.recover=true 로 켜면 손상 앞까지 살릴 수 있습니다", replayed.damage());
                }
                Path copy = opened.keepOriginal();
                LOGGER.log(Level.WARNING, "seonMap 파일이 손상되어 그 앞까지만 살립니다: " + reason
                        + ". 원본은 " + copy + " 에 남겼습니다");
                // 묶음이 중간까지만 실행됐을 수 있어 비우고 손상 앞까지 다시 읽는다
                for (Database db : databases) {
                    db.entries.clear();
                }
                replay(file, length, replayed.completed());
            } else if (replayed.end() < length) {
                // 중간의 길이 값이 깨져도 덜 쓰인 것으로 보인다. 뒤의 멀쩡한 명령까지 버릴 수 있어 남겨 둔다
                Path copy;
                try (InputStream tail = new Section(file, replayed.end(), length)) {
                    copy = opened.keepTail(tail);
                }
                LOGGER.log(Level.WARNING, "seonMap 파일 끝의 덜 쓰인 " + (length - replayed.end())
                        + "바이트를 버립니다: " + file + ". 버린 부분은 " + copy + " 에 남겼습니다");
            }
        } finally {
            isLoading = false;
        }
        for (Database db : databases) {
            db.entries.values().removeIf(this::expired);
        }
    }

    /** 앞에서부터 limit 개까지 실행한다. */
    private Replayed replay(Path file, long length, long limit) throws IOException {
        Client loader = new Client(0) {
            @Override
            protected void push(Object message) {
                // 복구 중에는 받을 사람이 없다
            }
        };
        loader.authenticated = true;
        long completed = 0;
        long end = 0;
        try (Section in = new Section(file, 0, length)) {
            RespReader reader = new RespReader(in);
            List<Bytes[]> transaction = null;
            Bytes[] args;
            while (completed < limit && (args = reader.read()) != null) {
                String name = args.length == 0 ? "" : args[0].toString();
                if (name.equals("MULTI")) {
                    if (transaction != null) {
                        throw new RespReader.ProtocolException("MULTI without EXEC");
                    }
                    transaction = new ArrayList<>();
                } else if (transaction != null && !name.equals("EXEC")) {
                    resolve(loader, args); // EXEC 가 깨졌으면 여기서 걸린다. 넘어가면 뒤의 명령이 모두 묶음에 쌓인다
                    transaction.add(args);
                } else {
                    for (Bytes[] item : transaction != null ? transaction : List.<Bytes[]>of(args)) {
                        run(loader, resolve(loader, item), item);
                    }
                    transaction = null;
                    completed++;
                    end = length - in.left - reader.buffered();
                }
            }
        } catch (EOFException ignored) {
            // 덜 쓰인 명령. end 뒤에 남은 것으로 알 수 있다
        } catch (RespReader.ProtocolException | RuntimeException e) {
            return new Replayed(completed, end, e);
        }
        return new Replayed(completed, end, null);
    }

    /**
     * 끝에 이어진 0 을 뺀 길이. 정상 파일은 CRLF 로 끝나므로 끝의 0 은 데이터가 아니다.
     * 전원이 꺼지면 크기만 늘어나고 내용은 0 인 채로 남는 파일시스템이 있다.
     */
    private static long contentLength(Path file) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            byte[] block = new byte[64 * 1024];
            long end = in.length();
            while (end > 0) {
                int size = (int) Math.min(block.length, end);
                in.seek(end - size);
                in.readFully(block, 0, size);
                while (size > 0 && block[size - 1] == 0) {
                    size--;
                    end--;
                }
                if (size > 0) {
                    break;
                }
            }
            return end;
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
                try {
                    if (log.failed()) {
                        rewrite(log);
                    }
                } finally {
                    log.close(); // 파일 잠금이 남으면 같은 JVM 에서 다시 열 수 없다
                }
            }
        } finally {
            lock.unlock();
        }
    }
}
