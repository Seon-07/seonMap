package com.seonmap.engine;

import com.seonmap.engine.Command.Kind;
import com.seonmap.store.Bytes;
import com.seonmap.store.Database;

import java.util.List;

/** 접속, 서버 정보, 트랜잭션. */
final class ConnectionCommands {

    /** 클라이언트가 기능 지원 여부를 판단할 때 보는 Redis 버전. */
    private static final String REDIS_VERSION = "7.4.0";

    private ConnectionCommands() {
    }

    static void register(Engine engine) {
        engine.register("PING", -1, Kind.READ, ConnectionCommands::ping);
        engine.register("ECHO", 2, Kind.READ, c -> c.arg(1));
        engine.register("AUTH", -2, Kind.PUBLIC, ConnectionCommands::auth);
        engine.register("HELLO", -1, Kind.PUBLIC, ConnectionCommands::hello);
        engine.register("QUIT", -1, Kind.PUBLIC, c -> {
            c.client.closing = true;
            return Reply.OK;
        });
        engine.register("RESET", 1, Kind.TRANSACTION, c -> {
            c.engine.reset(c.client);
            c.client.database = 0;
            c.client.name = "";
            c.client.protocol = 2;
            c.client.authenticated = !c.engine.passwordRequired();
            return new Reply.Simple("RESET");
        });
        engine.register("SELECT", 2, Kind.READ, c -> {
            long index = c.longArg(1);
            if (index < 0 || index >= c.engine.databases().length) {
                throw new CommandException("ERR DB index is out of range");
            }
            c.client.database = (int) index;
            return Reply.OK;
        });
        engine.register("CLIENT", -2, Kind.READ, ConnectionCommands::client);
        engine.register("COMMAND", -1, Kind.READ, c -> List.of());
        engine.register("CONFIG", -2, Kind.READ, c -> {
            if (c.option(1).equals("GET")) {
                return new Reply.Pairs(List.of());
            }
            throw new CommandException("ERR CONFIG " + c.option(1) + " is not supported by seonMap");
        });
        engine.register("INFO", -1, Kind.READ, ConnectionCommands::info);
        engine.register("TIME", 1, Kind.READ, c -> {
            long now = System.currentTimeMillis();
            return List.of(Long.toString(now / 1000), Long.toString(now % 1000 * 1000));
        });
        engine.register("DBSIZE", 1, Kind.READ, c -> (long) c.db.entries.size());
        engine.register("FLUSHDB", -1, Kind.WRITE, c -> {
            c.engine.flush(c.db);
            c.changedAll();
            return Reply.OK;
        });
        engine.register("FLUSHALL", -1, Kind.WRITE, c -> {
            for (Database db : c.engine.databases()) {
                c.engine.flush(db);
            }
            c.changedAll();
            return Reply.OK;
        });

        engine.register("MULTI", 1, Kind.TRANSACTION, c -> {
            if (c.client.inTransaction) {
                throw new CommandException("ERR MULTI calls can not be nested");
            }
            c.client.inTransaction = true;
            return Reply.OK;
        });
        engine.register("EXEC", 1, Kind.TRANSACTION, c -> c.engine.executeTransaction(c.client));
        engine.register("DISCARD", 1, Kind.TRANSACTION, c -> {
            if (!c.client.inTransaction) {
                throw new CommandException("ERR DISCARD without MULTI");
            }
            c.client.endTransaction();
            return Reply.OK;
        });
        engine.register("WATCH", -2, Kind.TRANSACTION, c -> {
            if (c.client.inTransaction) {
                throw new CommandException("ERR WATCH inside MULTI is not allowed");
            }
            for (Bytes key : c.argsFrom(1)) {
                c.entry(key); // 이미 만료된 키를 먼저 지워 EXEC 때 변경으로 오인하지 않게 한다
                c.client.watch(c.db, key);
            }
            return Reply.OK;
        });
        engine.register("UNWATCH", 1, Kind.READ, c -> {
            c.client.unwatch();
            return Reply.OK;
        });
    }

    private static Object ping(Call c) {
        if (c.count() > 2) {
            throw new CommandException("ERR wrong number of arguments for 'ping' command");
        }
        boolean subscribed = !c.client.channels.isEmpty() || !c.client.patterns.isEmpty();
        if (subscribed && c.client.protocol == 2) {
            return List.of("pong", c.count() == 2 ? c.arg(1) : "");
        }
        return c.count() == 2 ? c.arg(1) : new Reply.Simple("PONG");
    }

    private static Object auth(Call c) {
        if (c.count() > 3) {
            throw CommandException.syntax();
        }
        if (!c.engine.passwordRequired()) {
            throw new CommandException("ERR AUTH called without any password configured for seonMap");
        }
        login(c, c.count() == 3 ? c.arg(1) : null, c.arg(c.count() - 1));
        return Reply.OK;
    }

    private static void login(Call c, Bytes user, Bytes password) {
        if (!c.engine.passwordMatches(user, password)) {
            throw new CommandException("WRONGPASS invalid username-password pair or user is disabled.");
        }
        c.client.authenticated = true;
    }

    private static Object hello(Call c) {
        int protocol = c.client.protocol;
        if (c.count() > 1) {
            String requested = c.option(1);
            if (!requested.equals("2") && !requested.equals("3")) {
                throw new CommandException("NOPROTO unsupported protocol version");
            }
            protocol = Integer.parseInt(requested);
        }
        String name = null;
        for (int i = 2; i < c.count(); i++) {
            switch (c.option(i)) {
                case "AUTH" -> {
                    Bytes user = c.arg(++i);
                    Bytes password = c.arg(++i);
                    // 비밀번호 없이 연 서버는 Redis 기본 사용자처럼 아무 비밀번호나 받는다
                    if (c.engine.passwordRequired()) {
                        login(c, user, password);
                    }
                }
                case "SETNAME" -> name = c.arg(++i).toString();
                default -> throw CommandException.syntax();
            }
        }
        if (!c.client.authenticated) {
            throw new CommandException("NOAUTH HELLO must be called with the client already authenticated, "
                    + "otherwise the HELLO <proto> AUTH <user> <pass> option can be used to authenticate the client "
                    + "and select the RESP protocol version at the same time");
        }
        c.client.protocol = protocol;
        if (name != null) {
            c.client.name = name;
        }
        return new Reply.Pairs(List.of(
                "server", "redis",
                "version", REDIS_VERSION,
                "proto", (long) protocol,
                "id", c.client.id,
                "mode", "standalone",
                "role", "master",
                "modules", List.of()));
    }

    private static Object client(Call c) {
        return switch (c.option(1)) {
            case "SETNAME" -> {
                c.client.name = c.arg(2).toString();
                yield Reply.OK;
            }
            case "GETNAME" -> c.client.name.isEmpty() ? null : c.client.name;
            case "ID" -> c.client.id;
            case "SETINFO" -> Reply.OK;
            default -> throw new CommandException("ERR CLIENT " + c.option(1) + " is not supported by seonMap");
        };
    }

    private static Object info(Call c) {
        Runtime runtime = Runtime.getRuntime();
        StringBuilder text = new StringBuilder("# Server\r\nredis_version:").append(REDIS_VERSION)
                .append("\r\nredis_mode:standalone\r\nserver_name:seonMap\r\n")
                .append("\r\n# Memory\r\nused_memory:").append(runtime.totalMemory() - runtime.freeMemory())
                .append("\r\n\r\n# Replication\r\nrole:master\r\n\r\n# Keyspace\r\n");
        for (Database db : c.engine.databases()) {
            if (!db.entries.isEmpty()) {
                long expiring = db.entries.values().stream()
                        .filter(entry -> entry.expireAt != Database.NO_EXPIRY).count();
                text.append("db").append(db.index).append(":keys=").append(db.entries.size())
                        .append(",expires=").append(expiring).append("\r\n");
            }
        }
        return text.toString();
    }
}
