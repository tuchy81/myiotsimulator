package com.myiot.edge.uplink;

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
import java.util.concurrent.atomic.AtomicLong;

/**
 * 디스크 FIFO 버퍼 (03-edge §3.6). SQLite WAL. 엔진 스레드에서만 쓴다(카운터는 다른 스레드에서 읽어도 된다).
 * 행에는 인코딩 직전의 메트릭 묶음(이름 기반 JSON)을 저장한다. alias·seq는 재전송 시점에 다시 매긴다.
 * 메타 테이블에는 재기동 후에도 이어야 하는 bdSeq를 둔다.
 */
public class BufferStore implements AutoCloseable {
    public record Row(long id, String deviceId, long createdTs, byte[] payload) {}

    private final Connection conn;
    private final long maxBytes;
    private final AtomicLong rows = new AtomicLong();
    private final AtomicLong bytes = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();

    public BufferStore(Path dir, long maxBytes) throws Exception {
        Files.createDirectories(dir);
        this.maxBytes = maxBytes;
        conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("buffer.db"));
        try (Statement s = conn.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=NORMAL");
            s.execute("CREATE TABLE IF NOT EXISTS buffer(id INTEGER PRIMARY KEY AUTOINCREMENT, device_id TEXT NOT NULL, created_ts INTEGER NOT NULL, payload BLOB NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT NOT NULL)");
            try (ResultSet r = s.executeQuery("SELECT COUNT(*), COALESCE(SUM(LENGTH(payload)),0) FROM buffer")) {
                r.next();
                rows.set(r.getLong(1));
                bytes.set(r.getLong(2));
            }
            String d = getMeta("dropped");
            if (d != null) dropped.set(Long.parseLong(d));
        }
    }

    public void append(String deviceId, long ts, byte[] payload) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO buffer(device_id, created_ts, payload) VALUES (?,?,?)")) {
            ps.setString(1, deviceId);
            ps.setLong(2, ts);
            ps.setBytes(3, payload);
            ps.executeUpdate();
        }
        rows.incrementAndGet();
        bytes.addAndGet(payload.length);
        enforceCapacity();
    }

    public List<Row> peek(int limit) throws SQLException {
        List<Row> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT id, device_id, created_ts, payload FROM buffer ORDER BY id LIMIT ?")) {
            ps.setInt(1, limit);
            try (ResultSet r = ps.executeQuery()) {
                while (r.next()) out.add(new Row(r.getLong(1), r.getString(2), r.getLong(3), r.getBytes(4)));
            }
        }
        return out;
    }

    /** id 이하의 행을 지운다(발행에 성공한 행). 지운 행 수를 돌려준다. */
    public long deleteUpTo(long id) throws SQLException {
        long n;
        long b;
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*), COALESCE(SUM(LENGTH(payload)),0) FROM buffer WHERE id <= ?")) {
            ps.setLong(1, id);
            try (ResultSet r = ps.executeQuery()) {
                r.next();
                n = r.getLong(1);
                b = r.getLong(2);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM buffer WHERE id <= ?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        }
        rows.addAndGet(-n);
        bytes.addAndGet(-b);
        return n;
    }

    /** 최대 용량을 넘으면 가장 오래된 행부터 지운다. */
    private void enforceCapacity() throws SQLException {
        while (bytes.get() > maxBytes && rows.get() > 0) {
            long avg = Math.max(1, bytes.get() / rows.get());
            int needed = (int) Math.min(100, Math.max(1, (bytes.get() - maxBytes + avg - 1) / avg));
            List<Row> oldest = peek(needed);
            if (oldest.isEmpty()) return;
            long n = deleteUpTo(oldest.get(oldest.size() - 1).id());
            dropped.addAndGet(n);
            putMeta("dropped", String.valueOf(dropped.get()));
        }
    }

    public boolean isEmpty() {
        return rows.get() == 0;
    }

    public long rows() {
        return rows.get();
    }

    public long bytes() {
        return bytes.get();
    }

    public long dropped() {
        return dropped.get();
    }

    public long maxBytes() {
        return maxBytes;
    }

    public String getMeta(String k) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT v FROM meta WHERE k = ?")) {
            ps.setString(1, k);
            try (ResultSet r = ps.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    public void putMeta(String k, String v) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO meta(k, v) VALUES (?,?) ON CONFLICT(k) DO UPDATE SET v = excluded.v")) {
            ps.setString(1, k);
            ps.setString(2, v);
            ps.executeUpdate();
        }
    }

    public java.util.Map<String, String> metaWithPrefix(String prefix) throws SQLException {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT k, v FROM meta WHERE k LIKE ? ORDER BY k")) {
            ps.setString(1, prefix + "%");
            try (ResultSet r = ps.executeQuery()) {
                while (r.next()) out.put(r.getString(1), r.getString(2));
            }
        }
        return out;
    }

    @Override
    public void close() throws SQLException {
        conn.close();
    }
}
