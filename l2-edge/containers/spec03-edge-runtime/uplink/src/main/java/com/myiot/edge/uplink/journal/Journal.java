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
import java.util.TreeMap;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 업링크 저널 (스펙 03 §7.1, B02). 1시간(UTC)에 SQLite 파일 1개. WAL + synchronous NORMAL.
 * 쓰기는 한 트랜잭션에 모았다가 1초마다 또는 500건마다(또는 로컬 버스 PUBACK 대기 묶음마다) 커밋한다.
 *
 * <pre>
 * B02 (아키텍처 §9.4 권고 채택):
 *  - 행 id = jid. 세그먼트를 넘어 단조 증가하는 64비트. 10,000 단위 블록을 meta(jid_reserved)에 먼저 예약하고
 *    메모리에서 부여한다. 재기동하면 예약 블록의 남은 번호는 버리고 다음 블록부터 쓴다 (재사용 금지).
 *  - 행 상태 state: 0 미송신, 1 송신·미확인, 2 확인됨(ack), 3 송신 완료·확인 불필요(커서 방식·sys·birth·conn).
 *  - 세그먼트 삭제: 보존 시간 경과, 또는 (ack 방식일 때) 세그먼트의 모든 행이 2·3. 용량 초과 시 오래된 것부터.
 *  - 이전 형식(세그먼트마다 id가 1부터, 커서 방식) 세그먼트는 처음 열 때 state 열을 더하고 id를 전역 번호로 다시 매긴다.
 * </pre>
 * 스레드 안전하지 않다. 엔진 실행기 한 스레드에서만 쓴다.
 */
public final class Journal implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(Journal.class);
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyyMMddHH").withZone(ZoneOffset.UTC);
    public static final String CURSOR_NAME = "sent";
    public static final int COMMIT_ROWS = 500;
    /** jid 예약 블록 크기 (B02). */
    public static final long JID_BLOCK = 10_000;
    /** 용량 한도: 파티션의 95% (스펙 03 §7.1). maxBytes가 있으면 그것도 본다. */
    public static final double CAPACITY_LIMIT = 0.95;
    /** 가득 참 경보: 한도의 90% (아키텍처 §9.4, buffer_full_warn). */
    public static final double WARN_LIMIT = 0.90;

    public static final int UNSENT = 0;
    public static final int SENT = 1;
    public static final int ACKED = 2;
    public static final int DONE = 3;

    private static final String META_JID = "jid_reserved";
    private static final String META_LAST_SENT_TS = "last_sent_ts";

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
    private boolean dirty;
    private String readSeg;
    private Connection readDb;
    /** 세그먼트 → {최소 jid, 최대 jid} (비었으면 0, 0). */
    private final TreeMap<String, long[]> segments = new TreeMap<>();
    private long droppedTotal;
    private long nextJid;
    private long reservedUpTo;
    private long unsentCount;
    private long unsentBytes;
    private Runnable onCommit = () -> { };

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
        List<String> names;
        try (Stream<Path> s = Files.list(dir)) {
            names = s.map(p -> p.getFileName().toString()).filter(n -> n.matches("seg-\\d{10}\\.db"))
                    .map(n -> n.substring(0, n.length() - 3)).sorted().toList();
        }
        migrateLegacy(names);
        for (String seg : names) loadSegment(seg);
        String v = meta("dropped_total");
        droppedTotal = v == null ? 0 : Long.parseLong(v);
        String r = meta(META_JID);
        long reserved = r == null ? 0 : Long.parseLong(r);
        long maxId = segments.values().stream().mapToLong(b -> b[1]).max().orElse(0);
        nextJid = Math.max(reserved, maxId) + 1;
        reservedUpTo = nextJid - 1;
        reserveBlock();
        log.info("journal opened: {} segments, next jid {}, unsent {}", segments.size(), nextJid, unsentCount);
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

    private static void createTable(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS msg (id INTEGER PRIMARY KEY, ts_ms INTEGER NOT NULL, "
                    + "device_id TEXT NOT NULL, kind INTEGER NOT NULL, payload BLOB NOT NULL, state INTEGER NOT NULL DEFAULT 0)");
            // 미송신·미확인 행만 담는 부분 색인: 백필 읽기, 세그먼트 완료 판정
            st.execute("CREATE INDEX IF NOT EXISTS msg_open ON msg(id) WHERE state < 2");
        }
    }

    private static boolean hasStateColumn(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(msg)")) {
            while (rs.next()) if ("state".equals(rs.getString("name"))) return true;
        }
        return false;
    }

    /**
     * 이전 형식 세그먼트 변환 (커서 방식 → 행 상태). 커서 이전 행과 birth·conn은 3(완료), 나머지는 0(미송신).
     * id는 세그먼트 순서대로 전역 번호로 다시 매겨 jid로 쓸 수 있게 한다.
     */
    private void migrateLegacy(List<String> names) throws SQLException {
        Pos cursor = loadCursor();
        long offset = 0;
        for (String seg : names) {
            try (Connection c = open(dir.resolve(seg + ".db"))) {
                boolean hasMsg;
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='msg'")) {
                    hasMsg = rs.next() && rs.getInt(1) > 0;
                }
                if (!hasMsg) continue;
                if (hasStateColumn(c)) {
                    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(id),0) FROM msg")) {
                        offset = Math.max(offset, rs.next() ? rs.getLong(1) : 0);
                    }
                    continue;
                }
                c.setAutoCommit(false);
                try (Statement st = c.createStatement()) {
                    st.execute("ALTER TABLE msg ADD COLUMN state INTEGER NOT NULL DEFAULT 0");
                    int cmp = cursor.segment().isEmpty() ? 1 : seg.compareTo(cursor.segment());
                    if (cmp < 0) st.execute("UPDATE msg SET state=3");
                    else if (cmp == 0) st.execute("UPDATE msg SET state=3 WHERE id <= " + cursor.id());
                    st.execute("UPDATE msg SET state=3 WHERE kind IN (2,3)");
                    // 음수로 한 번 옮긴 뒤 되돌려 PRIMARY KEY 충돌 없이 번호를 민다
                    st.execute("UPDATE msg SET id = -(id + " + offset + ")");
                    st.execute("UPDATE msg SET id = -id");
                    try (ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(id),0) FROM msg")) {
                        offset = Math.max(offset, rs.next() ? rs.getLong(1) : 0);
                    }
                }
                c.commit();
                log.warn("journal segment {} migrated to row-state format (jid up to {})", seg, offset);
            }
        }
    }

    private void loadSegment(String seg) throws SQLException {
        Connection c = conn(seg);
        createTable(c);
        try (Statement st = c.createStatement()) {
            // 재기동: 송신·미확인 행은 ack가 올지 알 수 없으니 미송신으로 되돌린다 (중복만 생긴다)
            st.executeUpdate("UPDATE msg SET state=0 WHERE state < 2 AND state=1");
            try (ResultSet rs = st.executeQuery("SELECT COALESCE(MIN(id),0), COALESCE(MAX(id),0) FROM msg")) {
                rs.next();
                segments.put(seg, new long[] {rs.getLong(1), rs.getLong(2)});
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*), COALESCE(SUM(LENGTH(payload)),0) FROM msg WHERE state < 2 AND state=0")) {
                rs.next();
                unsentCount += rs.getLong(1);
                unsentBytes += rs.getLong(2);
            }
        }
    }

    // ---------------------------------------------------------------- jid

    private long allocateJid() throws SQLException {
        if (nextJid > reservedUpTo) reserveBlock();
        return nextJid++;
    }

    /** jid 예약은 정전에도 남아야 한다 (재사용 금지). 이 쓰기만 synchronous=FULL로 한다. */
    private void reserveBlock() throws SQLException {
        reservedUpTo += JID_BLOCK;
        try (Statement st = cursorDb.createStatement()) {
            st.execute("PRAGMA synchronous=FULL");
            putMeta(META_JID, String.valueOf(reservedUpTo));
            st.execute("PRAGMA synchronous=NORMAL");
        }
    }

    /** 다음에 부여할 jid (시험·지표용). */
    public long nextJid() {
        return nextJid;
    }

    // ---------------------------------------------------------------- 쓰기

    /** 현재 시각의 세그먼트에 state로 덧붙인다. 매시 정각(UTC)에 새 세그먼트로 넘어간다. */
    public Pos append(long tsMs, String deviceId, int kind, byte[] payload, int state) throws SQLException {
        String seg = segmentName(clock.getAsLong());
        if (!seg.equals(writeSeg)) roll(seg);
        long jid = allocateJid();
        insert.setLong(1, jid);
        insert.setLong(2, tsMs);
        insert.setString(3, deviceId == null ? "" : deviceId);
        insert.setInt(4, kind);
        insert.setBytes(5, payload);
        insert.setInt(6, state);
        insert.executeUpdate();
        long[] b = segments.get(seg);
        if (b[0] == 0) b[0] = jid;
        b[1] = jid;
        if (state == UNSENT) {
            unsentCount++;
            unsentBytes += payload.length;
        }
        if (++uncommitted >= COMMIT_ROWS) commit();
        return new Pos(writeSeg, jid);
    }

    /** 미송신으로 덧붙인다. */
    public Pos append(long tsMs, String deviceId, int kind, byte[] payload) throws SQLException {
        return append(tsMs, deviceId, kind, payload, UNSENT);
    }

    private void roll(String seg) throws SQLException {
        closeWriter();
        if (seg.equals(readSeg)) closeReader();
        writeDb = open(dir.resolve(seg + ".db"));
        createTable(writeDb);
        writeDb.setAutoCommit(false);
        insert = writeDb.prepareStatement("INSERT INTO msg(id, ts_ms, device_id, kind, payload, state) VALUES (?,?,?,?,?,?)");
        writeSeg = seg;
        segments.putIfAbsent(seg, new long[] {0, 0});
        uncommitted = 0;
        log.info("journal segment {}", seg);
    }

    /** 커밋 직후에 부를 것 (로컬 버스 PUBACK 내보내기). */
    public void onCommit(Runnable r) {
        this.onCommit = r == null ? () -> { } : r;
    }

    /** 모아 둔 쓰기를 커밋하고 커밋 후크를 부른다. 커밋할 것이 없어도 후크는 부른다 (이전 기록은 이미 커밋됐다). */
    public void commit() throws SQLException {
        if (writeDb != null && (uncommitted > 0 || dirty)) {
            writeDb.commit();
        }
        uncommitted = 0;
        dirty = false;
        onCommit.run();
    }

    /** 커밋되지 않은 덧붙임 수. */
    public int uncommitted() {
        return uncommitted;
    }

    // ---------------------------------------------------------------- 읽기

    /** afterJid 다음의 미송신 행을 jid 순으로 최대 limit건. */
    public List<Rec> readUnsent(long afterJid, int limit) throws SQLException {
        List<Rec> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : segments.entrySet()) {
            if (e.getValue()[1] <= afterJid) continue;
            try (PreparedStatement ps = conn(e.getKey()).prepareStatement(
                    "SELECT id, ts_ms, device_id, kind, payload FROM msg WHERE state < 2 AND state = 0 AND id > ? ORDER BY id LIMIT ?")) {
                ps.setLong(1, afterJid);
                ps.setInt(2, limit - out.size());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Rec(new Pos(e.getKey(), rs.getLong(1)), rs.getLong(2), rs.getString(3), rs.getInt(4), rs.getBytes(5)));
                    }
                }
            }
            if (out.size() >= limit) break;
        }
        return out;
    }

    /** jid 순으로 모든 행 (시험·검사용). */
    public List<Rec> readAll(int limit) throws SQLException {
        List<Rec> out = new ArrayList<>();
        for (String seg : segments.keySet()) {
            try (PreparedStatement ps = conn(seg).prepareStatement("SELECT id, ts_ms, device_id, kind, payload FROM msg ORDER BY id LIMIT ?")) {
                ps.setInt(1, limit - out.size());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(new Rec(new Pos(seg, rs.getLong(1)), rs.getLong(2), rs.getString(3), rs.getInt(4), rs.getBytes(5)));
                }
            }
            if (out.size() >= limit) break;
        }
        return out;
    }

    /** 행의 상태. 없으면 -1 (시험용). */
    public int stateOf(long jid) throws SQLException {
        String seg = segmentOf(jid);
        if (seg == null) return -1;
        try (Statement st = conn(seg).createStatement(); ResultSet rs = st.executeQuery("SELECT state FROM msg WHERE id = " + jid)) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    private String segmentOf(long jid) {
        for (Map.Entry<String, long[]> e : segments.entrySet()) {
            long[] b = e.getValue();
            if (b[0] != 0 && jid >= b[0] && jid <= b[1]) return e.getKey();
        }
        return null;
    }

    /** 전체 행 수. */
    public long rowCount() throws SQLException {
        long n = 0;
        for (String seg : segments.keySet()) n += scalar(seg, "SELECT COUNT(*) FROM msg");
        return n;
    }

    /** 가장 오래된(jid가 가장 작은) 미송신 행의 수집 시각. 없으면 0. */
    public long oldestUnsentTs() throws SQLException {
        if (unsentCount <= 0) return 0;
        for (String seg : segments.keySet()) {
            long ts = scalar(seg, "SELECT COALESCE((SELECT ts_ms FROM msg WHERE state < 2 AND state = 0 ORDER BY id LIMIT 1),0)");
            if (ts > 0) return ts;
        }
        return 0;
    }

    public long unsentCount() {
        return unsentCount;
    }

    public long unsentBytes() {
        return unsentBytes;
    }

    /** 남아 있는 가장 작은 jid. 비었으면 다음 jid. */
    public long firstJid() {
        for (long[] b : segments.values()) if (b[0] != 0) return b[0];
        return nextJid;
    }

    // ---------------------------------------------------------------- 상태 바꾸기

    /** 미송신 행(연속한 jid 묶음)을 송신(1) 또는 완료(3)로. recs는 readUnsent가 준 순서 또는 방금 덧붙인 행이다. */
    public void markSent(List<Rec> recs, int newState) throws SQLException {
        if (recs.isEmpty()) return;
        int i = 0;
        while (i < recs.size()) {
            String seg = recs.get(i).pos().segment();
            int j = i;
            long bytes = 0;
            while (j < recs.size() && recs.get(j).pos().segment().equals(seg)) bytes += recs.get(j++).payload().length;
            long n = update(seg, "UPDATE msg SET state=" + newState + " WHERE id BETWEEN " + recs.get(i).pos().id()
                    + " AND " + recs.get(j - 1).pos().id() + " AND state < 2 AND state = 0");
            unsentCount = Math.max(0, unsentCount - n);
            unsentBytes = Math.max(0, unsentBytes - (n == j - i ? bytes : bytes * n / (j - i)));
            i = j;
        }
    }

    /** 브리지 확인 [a, b]: 미송신·미확인 행을 2로. 바뀐 행 수. */
    public long markAcked(long a, long b) throws SQLException {
        long changed = 0;
        for (Map.Entry<String, long[]> e : overlapping(a, b)) {
            String where = " WHERE id BETWEEN " + a + " AND " + b + " AND state < 2";
            long[] unsent = countBytes(e.getKey(), where + " AND state = 0");
            changed += update(e.getKey(), "UPDATE msg SET state=2" + where);
            unsentCount = Math.max(0, unsentCount - unsent[0]);
            unsentBytes = Math.max(0, unsentBytes - unsent[1]);
        }
        return changed;
    }

    /** 송신·미확인(1) [a, b]를 미송신으로 되돌린다 (ack 시간 초과, 재접속). 바뀐 행 수. */
    public long revertSent(long a, long b) throws SQLException {
        long changed = 0;
        for (Map.Entry<String, long[]> e : overlapping(a, b)) {
            String where = " WHERE id BETWEEN " + a + " AND " + b + " AND state < 2 AND state = 1";
            long[] cb = countBytes(e.getKey(), where);
            if (cb[0] == 0) continue;
            changed += update(e.getKey(), "UPDATE msg SET state=0" + where);
            unsentCount += cb[0];
            unsentBytes += cb[1];
        }
        return changed;
    }

    /**
     * 커서 방식 되감기 (스펙 03 §7.2): 수집 시각이 fromTs 이후이고 완료(3)로 표시된 data·sys 행을 미송신으로 되돌린다.
     * 바뀐 행 수.
     */
    public long rewindDone(long fromTs) throws SQLException {
        long changed = 0;
        String first = segmentName(fromTs);
        for (String seg : segments.tailMap(first, true).keySet()) {
            String where = " WHERE state = 3 AND kind IN (1,4) AND ts_ms >= " + fromTs;
            long[] cb = countBytes(seg, where);
            if (cb[0] == 0) continue;
            changed += update(seg, "UPDATE msg SET state=0" + where);
            unsentCount += cb[0];
            unsentBytes += cb[1];
        }
        return changed;
    }

    private List<Map.Entry<String, long[]>> overlapping(long a, long b) {
        List<Map.Entry<String, long[]>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : segments.entrySet()) {
            long[] r = e.getValue();
            if (r[0] != 0 && r[0] <= b && r[1] >= a) out.add(e);
        }
        return out;
    }

    private long[] countBytes(String seg, String where) throws SQLException {
        try (Statement st = conn(seg).createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*), COALESCE(SUM(LENGTH(payload)),0) FROM msg" + where)) {
            return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2)} : new long[2];
        }
    }

    private long update(String seg, String sql) throws SQLException {
        try (Statement st = conn(seg).createStatement()) {
            int n = st.executeUpdate(sql);
            if (seg.equals(writeSeg) && n > 0) dirty = true; // 쓰는 중인 세그먼트는 다음 커밋에 같이 나간다
            return n;
        }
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

    /** 이전 형식의 커서 (변환에만 쓴다). */
    public Pos loadCursor() throws SQLException {
        try (PreparedStatement ps = cursorDb.prepareStatement("SELECT segment, last_id FROM cursor WHERE name = ?")) {
            ps.setString(1, CURSOR_NAME);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Pos(rs.getString(1), rs.getLong(2)) : Pos.START;
            }
        }
    }

    /** 마지막으로 보낸 기록의 수집 시각 (재기동 뒤 커서 방식 되감기 기준). */
    public long lastSentTs() throws SQLException {
        String v = meta(META_LAST_SENT_TS);
        return v == null ? 0 : Long.parseLong(v);
    }

    public void saveLastSentTs(long ts) throws SQLException {
        putMeta(META_LAST_SENT_TS, String.valueOf(ts));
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
     * 세그먼트 정리 (스펙 03 §7.1, B02). 쓰는 중인 세그먼트는 지우지 않는다.
     * <ol>
     * <li>보존 기간(retainHours)이 지난 세그먼트</li>
     * <li>deleteCompleted이면(ack 방식) 모든 행이 확인·완료된 세그먼트</li>
     * <li>용량 한도(파티션 95% 또는 maxBytes)를 넘으면 가장 오래된 세그먼트부터</li>
     * </ol>
     * 지운 세그먼트의 미송신·미확인 행은 buffer_dropped_total에 더한다.
     *
     * @return 지운 세그먼트 수
     */
    public int maintain(boolean deleteCompleted) throws SQLException {
        int n = 0;
        String oldestKept = segmentName(clock.getAsLong() - retainHours * 3_600_000L);
        while (!segments.isEmpty() && segments.firstKey().compareTo(oldestKept) < 0 && !segments.firstKey().equals(writeSeg)) {
            drop(segments.firstKey(), "retention");
            n++;
        }
        if (deleteCompleted) {
            for (String seg : new ArrayList<>(segments.keySet())) {
                if (seg.equals(writeSeg)) continue;
                if (scalar(seg, "SELECT COUNT(*) FROM msg WHERE state < 2") == 0) {
                    drop(seg, "all rows acknowledged");
                    n++;
                }
            }
        }
        while (segments.size() > 1 && overCapacity() && !segments.firstKey().equals(writeSeg)) {
            drop(segments.firstKey(), "capacity");
            n++;
        }
        return n;
    }

    /** 이전 API 호환: 커서 대신 행 상태를 쓰므로 커서는 그대로 돌려준다. */
    public Pos maintain(Pos cursor) throws SQLException {
        maintain(false);
        return cursor;
    }

    private boolean overCapacity() {
        if (maxBytes > 0 && totalBytes() > maxBytes) return true;
        return partitionUsed.getAsDouble() >= CAPACITY_LIMIT;
    }

    /** 가득 참 경보: 한도의 90% (파티션 90% 또는 maxBytes의 90%). */
    public boolean fullWarn() {
        if (maxBytes > 0 && totalBytes() >= (long) (maxBytes * WARN_LIMIT)) return true;
        return partitionUsed.getAsDouble() >= WARN_LIMIT;
    }

    private void drop(String seg, String why) throws SQLException {
        long open = scalar(seg, "SELECT COUNT(*) FROM msg WHERE state < 2");
        long[] unsent = countBytes(seg, " WHERE state < 2 AND state = 0");
        if (seg.equals(readSeg)) closeReader();
        segments.remove(seg);
        for (String suffix : new String[] {".db", ".db-wal", ".db-shm"}) {
            try {
                Files.deleteIfExists(dir.resolve(seg + suffix));
            } catch (IOException e) {
                log.warn("cannot delete {}{}: {}", seg, suffix, e.toString());
            }
        }
        unsentCount = Math.max(0, unsentCount - unsent[0]);
        unsentBytes = Math.max(0, unsentBytes - unsent[1]);
        if (open > 0) {
            droppedTotal += open;
            putMeta("dropped_total", String.valueOf(droppedTotal));
            log.warn("journal segment {} deleted ({}), {} unsent/unacknowledged records dropped", seg, why, open);
        } else {
            log.info("journal segment {} deleted ({})", seg, why);
        }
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
        return List.copyOf(segments.keySet());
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
        dirty = false;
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

    /** 커밋하지 않고 연결만 버린다 (시험: 커밋 전 kill -9 흉내). */
    public void abandon() {
        try {
            if (writeDb != null) writeDb.rollback();
        } catch (SQLException ignored) {
            // 시험용
        }
        try {
            if (writeDb != null) writeDb.close();
        } catch (SQLException ignored) {
            // 시험용
        }
        writeDb = null;
        writeSeg = null;
        closeReader();
        try {
            cursorDb.close();
        } catch (SQLException ignored) {
            // 시험용
        }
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
