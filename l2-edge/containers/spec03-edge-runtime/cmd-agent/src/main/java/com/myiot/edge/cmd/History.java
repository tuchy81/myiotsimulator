package com.myiot.edge.cmd;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 명령 처리 이력 (스펙 03 §8.2). 컨테이너 볼륨의 SQLite에 24시간 보관한다. commandId 중복 검사(G4-4)의 근거다. */
public class History implements AutoCloseable {
    public static final long RETAIN_MS = 24 * 3_600_000L;
    private final Connection db;

    /** dir이 null이면 메모리 DB (시험용). */
    public History(Path dir) throws Exception {
        if (dir != null) Files.createDirectories(dir);
        db = DriverManager.getConnection(dir == null ? "jdbc:sqlite::memory:" : "jdbc:sqlite:" + dir.resolve("history.db"));
        try (Statement st = db.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("CREATE TABLE IF NOT EXISTS cmd (command_id TEXT PRIMARY KEY, received_ms INTEGER NOT NULL, "
                    + "device_id TEXT, command_code INTEGER, value TEXT, stage TEXT NOT NULL, reason TEXT, updated_ms INTEGER NOT NULL)");
        }
    }

    public synchronized boolean seen(String commandId) throws Exception {
        try (PreparedStatement ps = db.prepareStatement("SELECT 1 FROM cmd WHERE command_id = ?")) {
            ps.setString(1, commandId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    public synchronized void remember(String commandId, long nowMs, String deviceId, Integer code, Object value) throws Exception {
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT OR IGNORE INTO cmd(command_id, received_ms, device_id, command_code, value, stage, updated_ms) VALUES (?,?,?,?,?,'RECEIVED',?)")) {
            ps.setString(1, commandId);
            ps.setLong(2, nowMs);
            ps.setString(3, deviceId);
            if (code == null) ps.setNull(4, java.sql.Types.INTEGER);
            else ps.setInt(4, code);
            ps.setString(5, value == null ? null : String.valueOf(value));
            ps.setLong(6, nowMs);
            ps.executeUpdate();
        }
    }

    public synchronized void update(String commandId, String stage, String reason, long nowMs) {
        try (PreparedStatement ps = db.prepareStatement("UPDATE cmd SET stage = ?, reason = ?, updated_ms = ? WHERE command_id = ?")) {
            ps.setString(1, stage);
            ps.setString(2, reason);
            ps.setLong(3, nowMs);
            ps.setString(4, commandId);
            ps.executeUpdate();
        } catch (Exception ignored) {
            // 이력 갱신 실패가 명령 처리를 막지 않는다
        }
    }

    /** 24시간이 지난 이력을 지운다. */
    public synchronized int purge(long nowMs) throws Exception {
        try (PreparedStatement ps = db.prepareStatement("DELETE FROM cmd WHERE received_ms < ?")) {
            ps.setLong(1, nowMs - RETAIN_MS);
            return ps.executeUpdate();
        }
    }

    public synchronized List<Map<String, Object>> recent(int limit) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = db.prepareStatement("SELECT * FROM cmd ORDER BY received_ms DESC LIMIT ?")) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) m.put(rs.getMetaData().getColumnName(i), rs.getObject(i));
                    out.add(m);
                }
            }
        }
        return out;
    }

    @Override
    public synchronized void close() throws Exception {
        db.close();
    }
}
