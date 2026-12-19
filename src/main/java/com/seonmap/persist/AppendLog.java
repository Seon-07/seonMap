package com.seonmap.persist;

import com.seonmap.net.RespWriter;
import com.seonmap.store.Bytes;
import com.seonmap.store.Database;
import com.seonmap.store.Database.Entry;
import com.seonmap.store.SortedSet;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 쓰기 명령을 RESP 형식으로 이어 쓰는 파일. 응답 전에 OS 로 넘기고 디스크 동기화는 1초마다 한다.
 * sync 를 뺀 메서드는 엔진 락 안에서만 부른다.
 */
public final class AppendLog {

    public record Record(int database, Bytes[] command) {
    }

    private static final System.Logger LOGGER = System.getLogger("com.seonmap");
    private static final long REWRITE_MIN_SIZE = 64L * 1024 * 1024;
    private static final int CHUNK = 500;

    private final Path file;
    private final FileChannel lockChannel;
    private volatile FileOutputStream out;
    private volatile boolean dirty;
    private volatile boolean failed;
    private int currentDatabase = -1;
    private long size;
    private long baseSize;

    public AppendLog(Path path) throws IOException {
        this.file = path.toAbsolutePath();
        Files.createDirectories(file.getParent());
        lockChannel = FileChannel.open(sibling(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = null;
        try {
            lock = lockChannel.tryLock();
        } catch (OverlappingFileLockException ignored) {
            // 같은 JVM 에서 이미 연 경우. 아래에서 함께 처리
        } finally {
            if (lock == null) {
                lockChannel.close();
            }
        }
        if (lock == null) {
            throw new IOException("seonMap 파일을 다른 앱이 쓰고 있습니다: " + file + " (seonmap.file 을 앱마다 다르게 지정하세요)");
        }
    }

    private Path sibling(String suffix) {
        return file.resolveSibling(file.getFileName() + suffix);
    }

    public boolean failed() {
        return failed;
    }

    public boolean needsRewrite() {
        return failed || (size > REWRITE_MIN_SIZE && size > baseSize * 2);
    }

    /** 실패하면 false. 이후 쓰기는 거부되고, 파일 전체를 다시 쓰는 데 성공하면 풀린다. */
    public boolean append(List<Record> records) {
        if (failed) {
            return false;
        }
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            boolean group = records.size() > 1;
            if (group) {
                RespWriter.command(buffer, Bytes.of("MULTI"));
            }
            for (Record record : records) {
                if (record.database() != currentDatabase) {
                    select(buffer, record.database());
                    currentDatabase = record.database();
                }
                RespWriter.command(buffer, record.command());
            }
            if (group) {
                RespWriter.command(buffer, Bytes.of("EXEC"));
            }
            buffer.writeTo(out);
            size += buffer.size();
            dirty = true;
            return true;
        } catch (IOException e) {
            failed = true;
            LOGGER.log(Level.ERROR, "seonMap 파일 쓰기 실패. 복구될 때까지 쓰기 명령을 거부합니다: " + file, e);
            return false;
        }
    }

    public void sync() {
        FileOutputStream target = out;
        if (!dirty || target == null) {
            return;
        }
        dirty = false;
        try {
            target.getFD().sync();
        } catch (IOException e) {
            if (target == out) { // 그사이 새 파일로 바뀌었다면 새 파일은 이미 동기화돼 있다
                failed = true;
                LOGGER.log(Level.ERROR, "seonMap 파일 동기화 실패: " + file, e);
            }
        }
    }

    /** 현재 데이터만 담은 새 파일로 바꾼다. 도중에 실패해도 기존 파일은 그대로 남는다. */
    public void rewrite(Database[] databases) throws IOException {
        Path temp = sibling(".tmp");
        try {
            Files.deleteIfExists(temp);
            createPrivate(temp); // 로그인 토큰이 들어갈 수 있어 소유자만 읽게 한다
            try (FileOutputStream raw = new FileOutputStream(temp.toFile())) {
                OutputStream buffered = new BufferedOutputStream(raw, 64 * 1024);
                for (Database db : databases) {
                    snapshot(buffered, db);
                }
                buffered.flush();
                raw.getFD().sync();
            }
            FileOutputStream previous = out;
            out = null;
            if (previous != null) {
                previous.close();
            }
            move(temp);
            out = new FileOutputStream(file.toFile(), true);
            size = Files.size(file);
            baseSize = size;
            currentDatabase = -1;
            dirty = false;
            failed = false;
        } catch (IOException e) {
            if (out == null) {
                failed = true;
            }
            throw e;
        }
    }

    private void move(Path temp) throws IOException {
        try {
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        try (FileChannel directory = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
            directory.force(true);
        } catch (IOException ignored) {
            // 폴더 동기화를 지원하지 않는 OS
        }
    }

    private static void createPrivate(Path path) throws IOException {
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(path);
        }
    }

    private static void select(OutputStream out, int database) throws IOException {
        RespWriter.command(out, Bytes.of("SELECT"), Bytes.of(Integer.toString(database)));
    }

    private static void snapshot(OutputStream out, Database db) throws IOException {
        if (db.entries.isEmpty()) {
            return;
        }
        select(out, db.index);
        for (Map.Entry<Bytes, Entry> item : db.entries.entrySet()) {
            Bytes key = item.getKey();
            Entry entry = item.getValue();
            switch (entry.value) {
                case Bytes value -> RespWriter.command(out, Bytes.of("SET"), key, value);
                case Map<?, ?> hash -> {
                    List<Bytes> flat = new ArrayList<>(hash.size() * 2);
                    hash.forEach((field, value) -> {
                        flat.add((Bytes) field);
                        flat.add((Bytes) value);
                    });
                    chunks(out, "HSET", key, flat);
                }
                case SortedSet zset -> {
                    List<Bytes> flat = new ArrayList<>(zset.size() * 2);
                    for (SortedSet.Item member : zset.items()) {
                        flat.add(Bytes.of(Double.toString(member.score())));
                        flat.add(member.member());
                    }
                    chunks(out, "ZADD", key, flat);
                }
                case Set<?> set -> chunks(out, "SADD", key, cast(set));
                case Collection<?> list -> chunks(out, "RPUSH", key, cast(list));
                default -> throw new IllegalStateException("unknown value type " + entry.value.getClass());
            }
            if (entry.expireAt != Database.NO_EXPIRY) {
                RespWriter.command(out, Bytes.of("PEXPIREAT"), key, Bytes.of(Long.toString(entry.expireAt)));
            }
        }
    }

    private static List<Bytes> cast(Collection<?> items) {
        return items.stream().map(Bytes.class::cast).toList();
    }

    /** CHUNK 는 짝수라 필드와 값의 쌍이 나뉘지 않는다. */
    private static void chunks(OutputStream out, String command, Bytes key, List<Bytes> items) throws IOException {
        for (int from = 0; from < items.size(); from += CHUNK) {
            List<Bytes> args = new ArrayList<>(List.of(Bytes.of(command), key));
            args.addAll(items.subList(from, Math.min(from + CHUNK, items.size())));
            RespWriter.command(out, args.toArray(new Bytes[0]));
        }
    }

    public void close() {
        try {
            FileOutputStream target = out;
            if (target != null) {
                sync();
                out = null;
                target.close();
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "seonMap 파일을 닫지 못했습니다: " + file, e);
        } finally {
            try {
                lockChannel.close();
            } catch (IOException ignored) {
                // 프로세스가 끝나면 풀린다
            }
        }
    }
}
