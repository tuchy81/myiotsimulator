package com.myiot.edge.uplink.journal;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 업링크 저널 (스펙 03 §7.1). 1시간(UTC)에 SQLite 파일 1개, 전송 위치는 cursor.db.
 * WAL + synchronous NORMAL. 쓰기는 한 트랜잭션에 모았다가 1초마다 또는 500건마다 커밋한다.
 * 스레드 안전하지 않다. 엔진 실행기 한 스레드에서만 쓴다.
 */
public final class Journal implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(Journal.class);
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyyMMddHH").withZone(ZoneOffset.UTC);
    public static final String CURSOR_NAME = "sent";
    public static final int COMMIT_ROWS = 500;
    /** 용량 한도: 파티션의 95% (스펙 03 §7.1). */
    public static final double CAPACITY_LIMIT = 0.95;

    private final Path dir;
    private final LongSupplier clock;
    private final int retainHours;
    private final long maxBytes;
    private final DoubleSupplier partitionUsed;

    private final Connection cursorDb;
    private String writeSeg;
    private Connection writeDb;
    private PreparedStatement insert;
    private int uncommitted;
    private long lastId;
    private String readSeg;
    private Connection readDb;
    private final TreeSet<String> segments = new TreeSet<>();
    private long droppedTotal;

    /**
     * @param maxBytes 0보다 크면 저널 전체 크기 한도 (개발·시험용). 0이면 파티션 사용률만 본다.
     * @param partitionUsed 저널 파티션 사용률(0–1). null이면 파일 시스템에서 읽는다.
     */
    public Journal(Path dir, LongSupplier clock, int retainHours, long maxBytes, DoubleSupplier partitionUsed) throws Exception {
        this.dir = dir;
        this.clock = clock;
        this.retainHours = retainHours;
        this.maxBytes = maxBytes;
        Files.createDirectories(dir);
        this.partitionUsed = partitionUsed != null ? partitionUsed : this::fsUsed;
        cursorDb = open(dir.resolve("cursor.db"));
        try (Statement st = cursorDb.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS cursor (name TEXT PRIMARY KEY, segment TEXT NOT NULL, "
                    + "last_id INTEGER NOT NULL, updated_ms INTEGER NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT NOT NULL)");
        }
        try (Stream<Path> s = Files.list(dir)) {
            s.map(p -> p.getFileName().toString()).filter(n -> n.matches("seg-\\d{10}\\.db"))
                    .forEach(n -> segments.add(n.substring(0, n.length() - 3)));
        }
        String v = meta("dropped_total");
        droppedTotal = v == null ? 0 : Long.parseLong(v);
    }

    public static String segmentName(long epochMs) {
        return "seg-" + HOUR.format(Instant.ofEpochMilli(epochMs));
    }

    private static Connection open(Path file) throws SQLException {
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA busy_timeout=5000");
        }
        return c;
    }

    // ---------------------------------------------------------------- 쓰기

    /** 현재 시각의 세그먼트에 덧붙인다. 매시 정각(UTC)에 새 세그먼트로 넘어간다. */
    public Pos append(long tsMs, String deviceId, int kind, byte[] payload) throws SQLException {
        String seg = segmentName(clock.getAsLong());
        if (!seg.equals(writeSeg)) roll(seg);
        insert.setLong(1, tsMs);
        insert.setString(2, deviceId == null ? "" : deviceId);
        insert.setInt(3, kind);
        insert.setBytes(4, payload);
        insert.executeUpdate();
        try (ResultSet rs = insert.getGeneratedKeys()) {
            lastId = rs.next() ? rs.getLong(1) : lastId + 1;
        }
        if (++uncommitted >= COMMIT_ROWS) commit();
        return new Pos(writeSeg, lastId);
    }

    private void roll(String seg) throws SQLException {
        closeWriter();
        if (seg.equals(readSeg)) closeReader();
        writeDb = open(dir.resolve(seg + ".db"));
        try (Statement st = writeDb.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS msg (id INTEGER PRIMARY KEY AUTOINCREMENT, ts_ms INTEGER NOT NULL, "
                    + "device_id TEXT NOT NULL, kind INTEGER NOT NULL, payload BLOB NOT NULL)");
            try (ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(id),0) FROM msg")) {
                lastId = rs.next() ? rs.getLong(1) : 0;
            }
        }
        writeDb.setAutoCommit(false);
        insert = writeDb.prepareStatement("INSERT INTO msg(ts_ms, device_id, kind, payload) VALUES (?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS);
        writeSeg = seg;
        segments.add(seg);
        uncommitted = 0;
        log.info("journal segment {}", seg);
    }

    /** 모아 둔 쓰기를 커밋한다 (1초마다 호출). */
    public void commit() throws SQLException {
        if (writeDb != null && uncommitted > 0) {
            writeDb.commit();
            uncommitted = 0;
        }
    }

    // ---------------------------------------------------------------- 읽기

    /** 가장 최근 기록의 위치. 비어 있으면 START. */
    public Pos head() throws SQLException {
        if (writeSeg != null && lastId > 0) return new Pos(writeSeg, lastId);
        for (String seg : segments.descendingSet()) {
            long max = scalar(seg, "SELECT COALESCE(MAX(id),0) FROM msg");
            if (max > 0) return new Pos(seg, max);
        }
        return Pos.START;
    }

    /** after 다음 기록부터 최대 limit건. 세그먼트 경계를 넘어 읽는다. */
    public List<Rec> read(Pos after, int limit) throws SQLException {
        List<Rec> out = new ArrayList<>();
        Pos cur = after;
        for (String seg : segments.tailSet(after.segment(), true)) {
            long from = seg.equals(cur.segment()) ? cur.id() : 0;
            try (PreparedStatement ps = conn(seg).prepareStatement(
                    "SELECT id, ts_ms, device_id, kind, payload FROM msg WHERE id > ? ORDER BY id LIMIT ?")) {
                ps.setLong(1, from);
                ps.setInt(2, limit - out.size());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Rec(new Pos(seg, rs.getLong(1)), rs.getLong(2), rs.getString(3), rs.getInt(4), rs.getBytes(5)));
                    }
                }
            }
            if (out.size() >= limit) break;
        }
        return out;
    }

    /** 커서가 가리키는 기록(근처)의 수집 시각. 없으면 0. */
    public long tsAt(Pos cursor) throws SQLException {
        if (cursor.segment().isEmpty() || !segments.contains(cursor.segment())) return 0;
        return scalar(cursor.segment(), "SELECT COALESCE(MAX(ts_ms),0) FROM msg WHERE id <= " + cursor.id()
                + " AND id > " + Math.max(0, cursor.id() - 50));
    }

    /**
     * 커서를 되감은 위치 (스펙 03 §7.2). 커서 이전 기록 가운데 수집 시각이 targetTs 이후인 첫 기록의 바로 앞을 돌려준다.
     * 되감을 것이 없으면 커서 그대로다.
     */
    public Pos rewindTo(Pos cursor, long targetTs) throws SQLException {
        if (cursor.segment().isEmpty() || !segments.contains(cursor.segment())) return cursor;
        Pos result = cursor;
        for (String seg : segments.headSet(cursor.segment(), true).descendingSet()) {
            long upper = seg.equals(cursor.segment()) ? cursor.id() : Long.MAX_VALUE;
            long min = scalar(seg, "SELECT COALESCE(MIN(id),0) FROM msg WHERE ts_ms >= " + targetTs + " AND id <= " + upper);
            if (min == 0) break;
            result = new Pos(seg, min - 1);
            long first = scalar(seg, "SELECT COALESCE(MIN(id),0) FROM msg");
            if (min > first) break; // 이 세그먼트 안에서 끝났다
        }
        return result;
    }

    /** after 뒤에 남은 기록 수 (상한 cap까지만 센다). */
    public long countAfter(Pos after, long cap) throws SQLException {
        long n = 0;
        for (String seg : segments.tailSet(after.segment(), true)) {
            long from = seg.equals(after.segment()) ? after.id() : 0;
            n += scalar(seg, "SELECT COUNT(*) FROM msg WHERE id > " + from);
            if (n >= cap) return cap;
        }
        return n;
    }

    /** after 뒤에 남은 페이로드 바이트 (buffer_bytes). */
    public long bytesAfter(Pos after) throws SQLException {
        long n = 0;
        for (String seg : segments.tailSet(after.segment(), true)) {
            long from = seg.equals(after.segment()) ? after.id() : 0;
            n += scalar(seg, "SELECT COALESCE(SUM(LENGTH(payload)),0) FROM msg WHERE id > " + from);
        }
        return n;
    }

    /** after 뒤 첫 기록의 수집 시각. 없으면 0 (buffer_oldest_age_s 계산용). */
    public long oldestTsAfter(Pos after) throws SQLException {
        List<Rec> r = read(after, 1);
        return r.isEmpty() ? 0 : r.get(0).tsMs();
    }

    private long scalar(String seg, String sql) throws SQLException {
        try (Statement st = conn(seg).createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private Connection conn(String seg) throws SQLException {
        if (seg.equals(writeSeg)) return writeDb; // 같은 연결이라 커밋 전 기록도 보인다
        if (!seg.equals(readSeg)) {
            closeReader();
            readDb = open(dir.resolve(seg + ".db"));
            readSeg = seg;
        }
        return readDb;
    }

    // ---------------------------------------------------------------- 커서 · 메타

    public Pos loadCursor() throws SQLException {
        try (PreparedStatement ps = cursorDb.prepareStatement("SELECT segment, last_id FROM cursor WHERE name = ?")) {
            ps.setString(1, CURSOR_NAME);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Pos(rs.getString(1), rs.getLong(2)) : Pos.START;
            }
        }
    }

    /** 세그먼트를 먼저 커밋하고 커서를 저장한다 (커서가 커밋되지 않은 기록을 가리키지 않게). */
    public void saveCursor(Pos pos) throws SQLException {
        commit();
        try (PreparedStatement ps = cursorDb.prepareStatement(
                "INSERT INTO cursor(name, segment, last_id, updated_ms) VALUES (?,?,?,?) "
                        + "ON CONFLICT(name) DO UPDATE SET segment=excluded.segment, last_id=excluded.last_id, updated_ms=excluded.updated_ms")) {
            ps.setString(1, CURSOR_NAME);
            ps.setString(2, pos.segment());
            ps.setLong(3, pos.id());
            ps.setLong(4, clock.getAsLong());
            ps.executeUpdate();
        }
    }

    public String meta(String key) throws SQLException {
        try (PreparedStatement ps = cursorDb.prepareStatement("SELECT v FROM meta WHERE k = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public void putMeta(String key, String value) throws SQLException {
        try (PreparedStatement ps = cursorDb.prepareStatement(
                "INSERT INTO meta(k, v) VALUES (?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    public Map<String, String> metaWithPrefix(String prefix) throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (PreparedStatement ps = cursorDb.prepareStatement("SELECT k, v FROM meta WHERE k LIKE ? ORDER BY k")) {
            ps.setString(1, prefix + "%");
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.put(rs.getString(1), rs.getString(2));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- 보존 · 용량

    /**
     * 보존 기간이 지난 세그먼트를 지우고, 용량 한도를 넘으면 가장 오래된 세그먼트부터 지운다 (스펙 03 §7.1).
     * 아직 보내지 않은 기록이 지워지면 buffer_dropped_total에 더하고 커서를 다음 세그먼트 앞으로 옮긴다.
     *
     * @return 정리 뒤의 커서 (바뀌지 않았으면 받은 그대로)
     */
    public Pos maintain(Pos cursor) throws SQLException {
        Pos cur = cursor;
        String oldestKept = segmentName(clock.getAsLong() - retainHours * 3_600_000L);
        while (!segments.isEmpty() && segments.first().compareTo(oldestKept) < 0 && !segments.first().equals(writeSeg)) {
            cur = drop(segments.first(), cur, "retention");
        }
        while (segments.size() > 1 && overCapacity() && !segments.first().equals(writeSeg)) {
            cur = drop(segments.first(), cur, "capacity");
        }
        return cur;
    }

    private boolean overCapacity() {
        if (maxBytes > 0 && totalBytes() > maxBytes) return true;
        return partitionUsed.getAsDouble() >= CAPACITY_LIMIT;
    }

    private Pos drop(String seg, Pos cursor, String why) throws SQLException {
        long unsent = 0;
        if (cursor.segment().compareTo(seg) <= 0) {
            long from = cursor.segment().equals(seg) ? cursor.id() : 0;
            unsent = scalar(seg, "SELECT COUNT(*) FROM msg WHERE id > " + from);
        }
        if (seg.equals(readSeg)) closeReader();
        segments.remove(seg);
        for (String suffix : new String[] {".db", ".db-wal", ".db-shm"}) {
            try {
                Files.deleteIfExists(dir.resolve(seg + suffix));
            } catch (IOException e) {
                log.warn("cannot delete {}{}: {}", seg, suffix, e.toString());
            }
        }
        if (unsent > 0) {
            droppedTotal += unsent;
            putMeta("dropped_total", String.valueOf(droppedTotal));
        }
        log.warn("journal segment {} deleted ({}), {} unsent records dropped", seg, why, unsent);
        if (cursor.segment().compareTo(seg) <= 0) {
            String next = segments.higher(seg);
            return next == null ? Pos.START : new Pos(next, 0);
        }
        return cursor;
    }

    public long droppedTotal() {
        return droppedTotal;
    }

    /** 저널 디렉터리의 세그먼트 파일 크기 합 (WAL 포함). */
    public long totalBytes() {
        long n = 0;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.filter(f -> f.getFileName().toString().startsWith("seg-")).toList()) {
                try {
                    n += Files.size(p);
                } catch (IOException ignored) {
                    // 방금 지워진 파일
                }
            }
        } catch (IOException e) {
            return 0;
        }
        return n;
    }

    /** 한도까지 남은 바이트: 파티션의 95%와 maxBytes 중 먼저 닿는 쪽. */
    public long remainingBytes() {
        long remain = Long.MAX_VALUE;
        try {
            FileStore fs = Files.getFileStore(dir);
            long total = fs.getTotalSpace();
            long used = total - fs.getUsableSpace();
            remain = Math.max(0, (long) (total * CAPACITY_LIMIT) - used);
        } catch (IOException ignored) {
            // 알 수 없음
        }
        if (maxBytes > 0) remain = Math.min(remain, Math.max(0, maxBytes - totalBytes()));
        return remain;
    }

    private double fsUsed() {
        try {
            FileStore fs = Files.getFileStore(dir);
            long total = fs.getTotalSpace();
            return total <= 0 ? 0 : 1.0 - (double) fs.getUsableSpace() / total;
        } catch (IOException e) {
            return 0;
        }
    }

    public List<String> segments() {
        return List.copyOf(segments);
    }

    private void closeWriter() {
        try {
            if (writeDb != null) {
                writeDb.commit();
                insert.close();
                writeDb.close();
            }
        } catch (SQLException e) {
            log.warn("closing segment {}: {}", writeSeg, e.toString());
        }
        writeDb = null;
        writeSeg = null;
        uncommitted = 0;
    }

    private void closeReader() {
        try {
            if (readDb != null) readDb.close();
        } catch (SQLException ignored) {
            // 닫는 중
        }
        readDb = null;
        readSeg = null;
    }

    @Override
    public void close() {
        closeWriter();
        closeReader();
        try {
            cursorDb.close();
        } catch (SQLException ignored) {
            // 닫는 중
        }
    }
}
