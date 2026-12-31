package com.myiot.edge.uplink;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.edge.uplink.journal.Journal;
import com.myiot.edge.uplink.journal.Pos;
import com.myiot.edge.uplink.journal.Rec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 업링크 저널 (스펙 03 §7.1, B02): 세그먼트, jid, 행 상태, 보존·확인·용량 삭제, 이전 형식 변환. */
class JournalTest {
    static final long T0 = 1_795_399_200_000L; // 2026-11-23T10:00:00Z (정각)
    @TempDir Path dir;
    AtomicLong clock = new AtomicLong(T0);

    Journal open(int retainHours, long maxBytes, AtomicReference<Double> used) throws Exception {
        return new Journal(dir, clock::get, retainHours, maxBytes, used == null ? () -> 0.0 : used::get);
    }

    static byte[] bytes(int n) {
        return new byte[n];
    }

    static Rec rec(Pos p, int len) {
        return new Rec(p, 0, "PLC-03", Rec.KIND_DATA, new byte[len]);
    }

    @Test
    void jidIsMonotonicAcrossHourlySegments() throws Exception {
        try (Journal j = open(72, 0, null)) {
            Pos a = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            clock.addAndGet(3_600_000);
            Pos b = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            assertEquals(Journal.segmentName(T0), a.segment());
            assertNotEquals(a.segment(), b.segment());
            assertEquals(1, a.id());
            assertEquals(2, b.id(), "jid는 세그먼트를 넘어 이어진다");
            assertTrue(Files.exists(dir.resolve(a.segment() + ".db")));
            List<Rec> unsent = j.readUnsent(0, 10);
            assertEquals(List.of(a, b), unsent.stream().map(Rec::pos).toList());
            assertEquals(List.of(b), j.readUnsent(1, 10).stream().map(Rec::pos).toList());
            assertEquals(2, j.unsentCount());
            assertEquals(20, j.unsentBytes());
        }
    }

    @Test
    void jidBlocksAreNeverReusedAcrossRestart() throws Exception {
        try (Journal j = open(72, 0, null)) {
            for (int i = 0; i < 3; i++) assertEquals(i + 1, j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1)).id());
            j.commit();
        }
        long second;
        try (Journal j = open(72, 0, null)) {
            // 예약 블록(1–10000)의 남은 번호는 버리고 다음 블록부터
            second = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1)).id();
            assertEquals(Journal.JID_BLOCK + 1, second);
            // 블록을 다 쓰면 다음 블록을 예약한다
            for (long i = 1; i < Journal.JID_BLOCK; i++) j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            assertEquals(2 * Journal.JID_BLOCK + 1, j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1)).id());
        }
        try (Journal j = open(72, 0, null)) {
            assertEquals(3 * Journal.JID_BLOCK + 1, j.nextJid());
        }
        // 세그먼트를 모두 지워도 예약값(cursor.db)이 남아 재사용하지 않는다
        try (var s = Files.list(dir)) {
            for (Path p : s.filter(f -> f.getFileName().toString().startsWith("seg-")).toList()) Files.delete(p);
        }
        try (Journal j = open(72, 0, null)) {
            assertTrue(j.nextJid() > 3 * Journal.JID_BLOCK);
        }
    }

    @Test
    void uncommittedRowsAreInvisibleToOtherConnectionsUntilCommit() throws Exception {
        try (Journal j = open(72, 0, null)) {
            AtomicLong commits = new AtomicLong();
            j.onCommit(commits::incrementAndGet);
            j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            assertEquals(0, countOnDisk(Journal.segmentName(T0)));
            assertEquals(1, j.uncommitted());
            j.commit();
            assertEquals(1, countOnDisk(Journal.segmentName(T0)));
            assertEquals(1, commits.get());
            for (int i = 0; i < Journal.COMMIT_ROWS; i++) j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            assertEquals(1 + Journal.COMMIT_ROWS, countOnDisk(Journal.segmentName(T0)), "500건마다 커밋");
            assertEquals(2, commits.get());
        }
    }

    long countOnDisk(String seg) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(seg + ".db"));
             Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM msg")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    void rowStatesSentAckedAndRevert() throws Exception {
        try (Journal j = open(72, 0, null)) {
            Pos a = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            Pos b = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            Pos c = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            j.markSent(List.of(rec(a, 10), rec(b, 10)), Journal.SENT);
            assertEquals(1, j.unsentCount());
            assertEquals(Journal.SENT, j.stateOf(a.id()));
            assertEquals(1, j.markAcked(a.id(), a.id()));
            assertEquals(Journal.ACKED, j.stateOf(a.id()));
            // 시간 초과: 송신·미확인을 미송신으로
            assertEquals(1, j.revertSent(a.id(), c.id()));
            assertEquals(Journal.UNSENT, j.stateOf(b.id()));
            assertEquals(Journal.ACKED, j.stateOf(a.id()), "확인된 행은 되돌리지 않는다");
            assertEquals(2, j.unsentCount());
            assertEquals(20, j.unsentBytes());
            // 되돌린 행이 늦게 확인돼도 2로
            j.markAcked(b.id(), c.id());
            assertEquals(0, j.unsentCount());
            assertEquals(0, j.unsentBytes());
        }
    }

    @Test
    void restartRevertsSentButUnackedRows() throws Exception {
        Pos a;
        try (Journal j = open(72, 0, null)) {
            a = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            Pos b = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            j.markSent(List.of(rec(a, 10), rec(b, 10)), Journal.SENT);
            j.markAcked(b.id(), b.id());
            j.commit();
        }
        try (Journal j = open(72, 0, null)) {
            assertEquals(1, j.unsentCount());
            assertEquals(a, j.readUnsent(0, 10).get(0).pos());
        }
    }

    @Test
    void segmentWithAllRowsAckedIsDeletedInAckMode() throws Exception {
        try (Journal j = open(72, 0, null)) {
            Pos a = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            Pos s = j.append(clock.get(), "", Rec.KIND_SYS, bytes(10), Journal.DONE);
            clock.addAndGet(3_600_000);
            Pos b = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            j.markSent(List.of(rec(a, 10)), Journal.SENT);
            assertEquals(0, j.maintain(true), "미확인 행이 있으면 지우지 않는다");
            j.markAcked(a.id(), a.id());
            assertEquals(0, j.maintain(false), "커서 방식에서는 보존 시간까지 둔다");
            assertEquals(1, j.maintain(true));
            assertEquals(List.of(b.segment()), j.segments());
            assertFalse(Files.exists(dir.resolve(a.segment() + ".db")));
            assertEquals(0, j.droppedTotal());
            assertEquals(b.id(), j.firstJid());
            assertTrue(s.id() < b.id());
            // 쓰는 중인 세그먼트는 다 확인돼도 지우지 않는다
            j.markSent(List.of(rec(b, 10)), Journal.SENT);
            j.markAcked(b.id(), b.id());
            assertEquals(0, j.maintain(true));
        }
    }

    @Test
    void rewindDoneRevertsRecentlySentDataBySampleTime() throws Exception {
        try (Journal j = open(72, 0, null)) {
            clock.set(T0 + 3_600_000 - 5_000); // 정각 5초 전
            for (int i = 0; i < 12; i++) { // 1초에 1건, 6번째부터 다음 세그먼트. 모두 보냄(3)
                j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1), Journal.DONE);
                clock.addAndGet(1000);
            }
            j.append(clock.get(), "PLC-03", Rec.KIND_BIRTH, bytes(1), Journal.DONE);
            long last = clock.get() - 1000;
            assertEquals(11, j.rewindDone(last - 10_000), "끊긴 시각 − 10초 이후의 data만 (birth 제외)");
            assertEquals(11, j.unsentCount());
            assertEquals(2, j.readUnsent(0, 100).get(0).pos().id());
        }
    }

    @Test
    void retentionDeletesOldSegmentsAndCountsOpenRows() throws Exception {
        try (Journal j = open(2, 0, null)) {
            Pos a = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1), Journal.DONE);
            clock.addAndGet(3_600_000);
            j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            clock.addAndGet(3_600_000);
            j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            assertEquals(0, j.maintain(false)); // 아직 2시간 안
            clock.addAndGet(3_600_000);
            j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            assertEquals(1, j.maintain(false));
            assertEquals(3, j.segments().size());
            assertFalse(Files.exists(dir.resolve(a.segment() + ".db")));
            assertEquals(0, j.droppedTotal()); // 지운 세그먼트는 다 보낸 것이었다
            clock.addAndGet(3_600_000);
            j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            j.maintain(false);
            assertEquals(1, j.droppedTotal(), "보존 시간이 지난 미송신 행은 유실로 센다");
            assertEquals(3, j.unsentCount());
        }
    }

    @Test
    void capacityDropsOldestCountsUnsentAndUnackedAndWarnsAt90() throws Exception {
        AtomicReference<Double> used = new AtomicReference<>(0.5);
        try (Journal j = open(72, 0, used)) {
            for (int h = 0; h < 3; h++) {
                for (int i = 0; i < 4; i++) j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(100));
                clock.addAndGet(3_600_000);
            }
            List<Rec> first = j.readUnsent(0, 2);
            j.markSent(first.subList(0, 1), Journal.DONE); // 1건 보냄(확인 불필요)
            j.markSent(first.subList(1, 2), Journal.SENT); // 1건 송신·미확인
            assertFalse(j.fullWarn());
            used.set(0.91);
            assertTrue(j.fullWarn(), "90% 경보");
            assertEquals(0, j.maintain(false));
            used.set(0.96); // 파티션 95% 초과 → 쓰는 중인 세그먼트만 남을 때까지 오래된 것부터 삭제
            String last = j.segments().get(2);
            assertEquals(2, j.maintain(false));
            assertEquals(List.of(last), j.segments());
            assertEquals(3 + 4, j.droppedTotal(), "미송신 2 + 미확인 1 + 둘째 세그먼트 4");
            assertEquals(4, j.unsentCount());
            assertNotNull(j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1)));
        }
        try (Journal j = open(72, 0, used)) {
            assertEquals(7, j.droppedTotal()); // 재기동 뒤에도 누적값 유지
        }
    }

    @Test
    void maxBytesLimitDropsOldest() throws Exception {
        try (Journal j = open(72, 20_000, null)) {
            for (int h = 0; h < 3; h++) {
                for (int i = 0; i < 20; i++) j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1000));
                j.commit();
                clock.addAndGet(3_600_000);
            }
            assertTrue(j.totalBytes() > 20_000);
            assertTrue(j.fullWarn());
            j.maintain(false);
            assertTrue(j.segments().size() < 3);
            assertTrue(j.droppedTotal() >= 20);
        }
    }

    @Test
    void legacyCursorSegmentsAreMigratedToGlobalJids() throws Exception {
        // 이전 형식: 세그먼트마다 id 1부터, 커서 seg1#2
        String s1 = Journal.segmentName(T0);
        String s2 = Journal.segmentName(T0 + 3_600_000);
        for (String seg : List.of(s1, s2)) {
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(seg + ".db")); Statement st = c.createStatement()) {
                st.execute("CREATE TABLE msg (id INTEGER PRIMARY KEY AUTOINCREMENT, ts_ms INTEGER NOT NULL, device_id TEXT NOT NULL, "
                        + "kind INTEGER NOT NULL, payload BLOB NOT NULL)");
                for (int i = 0; i < 3; i++) st.execute("INSERT INTO msg(ts_ms, device_id, kind, payload) VALUES (" + T0 + ", 'PLC-03', 1, x'00')");
            }
        }
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("cursor.db")); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE cursor (name TEXT PRIMARY KEY, segment TEXT NOT NULL, last_id INTEGER NOT NULL, updated_ms INTEGER NOT NULL)");
            st.execute("INSERT INTO cursor VALUES ('sent', '" + s1 + "', 2, 0)");
        }
        clock.set(T0 + 2 * 3_600_000);
        try (Journal j = open(72, 0, null)) {
            List<Rec> unsent = j.readUnsent(0, 100);
            // seg1#3 → jid 3, seg2#1..3 → jid 4..6 (커서 이전 2건은 보낸 것)
            assertEquals(List.of(3L, 4L, 5L, 6L), unsent.stream().map(r -> r.pos().id()).toList());
            assertEquals(Journal.DONE, j.stateOf(1));
            assertTrue(j.nextJid() > 6);
            assertTrue(j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1)).id() > 6);
        }
    }
}
