package dash.share;

import dash.mcp.McpJson;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What the Dash modules of several servers share: the money and the saved values of the players. Every server sends its changes and
 * gets the changes of the others. Money arrives as amounts to add, so two servers never overwrite each other; other values are
 * replaced as a whole. Changes are numbered by each server, so one that is sent twice counts once.
 */
public final class SharedData implements AutoCloseable {
    public static final String MONEY = "$money";
    public static final int MAX_BODY = 1024 * 1024;
    static final int MAX_OPS = 1000;
    static final int MAX_CHANGES = 1000;
    static final int MAX_VALUE = 64 * 1024;
    static final double MAX_MONEY = 1e12;
    /** More than this and new values are refused; money still works. */
    static final long MAX_BYTES = 1024L * 1024 * 1024;
    private static final int MAX_CLIENTS = 20;

    private final Connection db;
    private final String epoch;

    public SharedData(Path file) throws SQLException, IOException {
        Path path = file.toAbsolutePath().normalize();
        Files.createDirectories(path.getParent());
        db = DriverManager.getConnection("jdbc:sqlite:" + path);
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("CREATE TABLE IF NOT EXISTS shared (k TEXT NOT NULL, p TEXT NOT NULL, name TEXT NOT NULL, v TEXT NOT NULL, seq INTEGER NOT NULL, PRIMARY KEY (k, p))");
            s.execute("CREATE INDEX IF NOT EXISTS shared_seq ON shared (seq)");
            s.execute("CREATE TABLE IF NOT EXISTS clients (client TEXT PRIMARY KEY, last INTEGER NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT NOT NULL)");
            s.execute("INSERT OR IGNORE INTO meta VALUES ('epoch', '" + UUID.randomUUID() + "')");
            try (ResultSet r = s.executeQuery("SELECT v FROM meta WHERE k = 'epoch'")) {
                r.next();
                epoch = r.getString(1);
            }
        }
    }

    /** One exchange with one server. Throws {@link IllegalArgumentException} when the request makes no sense. */
    public synchronized String sync(long serverId, String json) throws SQLException {
        Map<String, Object> in = McpJson.parseObject(json);
        String client = serverId + ":" + text(in, "client", 64);
        long since = number(in, "since");
        String known = in.get("epoch") instanceof String s ? s : "";
        boolean reset = !known.isEmpty() && !known.equals(epoch); // this database is new: the server has to send everything again
        List<Object> ops = McpJson.asArray(in.get("ops"));
        if (ops == null || ops.size() > MAX_OPS) {
            throw new IllegalArgumentException("ops");
        }
        db.setAutoCommit(false);
        try {
            long last = last(client);
            long seq = seq();
            if (!reset) {
                for (Object o : ops) {
                    Map<String, Object> op = McpJson.asObject(o);
                    if (op == null) {
                        throw new IllegalArgumentException("op");
                    }
                    long n = number(op, "n");
                    if (n > last) {
                        seq = apply(op, seq);
                        last = n;
                    }
                }
                try (PreparedStatement s = db.prepareStatement("INSERT INTO clients VALUES (?, ?) ON CONFLICT (client) DO UPDATE SET last = excluded.last")) {
                    s.setString(1, client);
                    s.setLong(2, last);
                    s.execute();
                }
                // a server that was set up again gets a new id; the oldest ones are forgotten
                try (PreparedStatement s = db.prepareStatement("DELETE FROM clients WHERE client LIKE ? AND rowid NOT IN (SELECT rowid FROM clients WHERE client LIKE ? ORDER BY rowid DESC LIMIT " + MAX_CLIENTS + ")")) {
                    s.setString(1, serverId + ":%");
                    s.setString(2, serverId + ":%");
                    s.execute();
                }
            }
            List<Object> changes = new ArrayList<>();
            long upTo = reset ? 0 : since;
            boolean more = false;
            if (!reset) {
                try (PreparedStatement s = db.prepareStatement("SELECT k, p, name, v, seq FROM shared WHERE seq > ? ORDER BY seq LIMIT " + (MAX_CHANGES + 1))) {
                    s.setLong(1, since);
                    try (ResultSet r = s.executeQuery()) {
                        int size = 0;
                        while (r.next()) {
                            size += r.getString(4).length();
                            if (changes.size() == MAX_CHANGES || size > 2_000_000 && !changes.isEmpty()) {
                                more = true;
                                break;
                            }
                            Object value = r.getString(1).equals(MONEY) ? (Object) Double.parseDouble(r.getString(4)) : McpJson.parseObject(r.getString(4));
                            changes.add(McpJson.obj("k", r.getString(1), "p", r.getString(2), "name", r.getString(3), "v", value));
                            upTo = r.getLong(5);
                        }
                    }
                }
            }
            db.commit();
            return McpJson.write(McpJson.obj("success", true, "epoch", epoch, "reset", reset, "last", last, "seq", upTo, "more", more, "changes", changes));
        } catch (SQLException | RuntimeException ex) {
            db.rollback();
            throw ex;
        } finally {
            db.setAutoCommit(true);
        }
    }

    private long apply(Map<String, Object> op, long seq) throws SQLException {
        String k = text(op, "k", 64);
        String p = UUID.fromString(text(op, "p", 36)).toString();
        String name = op.get("name") instanceof String s && s.matches("[A-Za-z0-9_.*+-]{1,32}") ? s : "";
        String t = text(op, "t", 8);
        boolean money = k.equals(MONEY);
        if (!money && !k.matches("[a-z][a-z0-9-]{1,39}")) {
            throw new IllegalArgumentException("k");
        }
        String before = null;
        try (PreparedStatement s = db.prepareStatement("SELECT v, name FROM shared WHERE k = ? AND p = ?")) {
            s.setString(1, k);
            s.setString(2, p);
            try (ResultSet r = s.executeQuery()) {
                if (r.next()) {
                    before = r.getString(1);
                    name = name.isEmpty() ? r.getString(2) : name;
                }
            }
        }
        String after;
        if (money) {
            if (!(op.get("v") instanceof Number v) || !Double.isFinite(v.doubleValue()) || !t.equals("add") && !t.equals("init") && !t.equals("forget")) {
                throw new IllegalArgumentException("v");
            }
            double had = before == null || t.equals("forget") ? 0 : Double.parseDouble(before);
            // two servers that are joined for the first time: the higher amount counts, not the sum
            double now = t.equals("init") ? Math.max(had, v.doubleValue()) : had + v.doubleValue();
            // below zero when the same money was spent on two servers: the player has to earn it again
            after = String.valueOf(Math.max(-MAX_MONEY, Math.min(MAX_MONEY, Math.round(now * 100) / 100.0)));
        } else {
            Map<String, Object> v = McpJson.asObject(op.get("v"));
            if (v == null || !t.equals("set") && !t.equals("init") && !t.equals("forget")) {
                throw new IllegalArgumentException("v");
            }
            after = t.equals("init") && before != null ? before : McpJson.write(v);
            if (bytes() > MAX_BYTES && (before == null || after.length() > before.length())) {
                throw new IllegalArgumentException("the shared data is full");
            }
            if (after.length() > MAX_VALUE) {
                throw new IllegalArgumentException("v is too large");
            }
        }
        if (t.equals("forget")) {
            name = ""; // the data of this player was erased; nothing personal stays
        }
        try (PreparedStatement s = db.prepareStatement("INSERT INTO shared VALUES (?, ?, ?, ?, ?) ON CONFLICT (k, p) DO UPDATE SET name = excluded.name, v = excluded.v, seq = excluded.seq")) {
            s.setString(1, k);
            s.setString(2, p);
            s.setString(3, name);
            s.setString(4, after);
            s.setLong(5, seq + 1);
            s.execute();
        }
        return seq + 1;
    }

    private long bytes() throws SQLException {
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT (SELECT page_count FROM pragma_page_count) * (SELECT page_size FROM pragma_page_size)")) {
            r.next();
            return r.getLong(1);
        }
    }

    private long seq() throws SQLException {
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT COALESCE(MAX(seq), 0) FROM shared")) {
            r.next();
            return r.getLong(1);
        }
    }

    private long last(String client) throws SQLException {
        try (PreparedStatement s = db.prepareStatement("SELECT last FROM clients WHERE client = ?")) {
            s.setString(1, client);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? r.getLong(1) : 0;
            }
        }
    }

    private static String text(Map<String, Object> from, String key, int max) {
        if (from.get(key) instanceof String s && !s.isEmpty() && s.length() <= max) {
            return s;
        }
        throw new IllegalArgumentException(key);
    }

    private static long number(Map<String, Object> from, String key) {
        if (from.get(key) instanceof Number n && n.doubleValue() >= 0 && n.doubleValue() < 9e15) {
            return n.longValue();
        }
        throw new IllegalArgumentException(key);
    }

    @Override
    public synchronized void close() throws SQLException {
        db.close();
    }
}
