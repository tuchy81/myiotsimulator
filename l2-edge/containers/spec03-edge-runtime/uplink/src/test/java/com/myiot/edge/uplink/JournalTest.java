package com.myiot.edge.uplink;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.edge.uplink.journal.Journal;
import com.myiot.edge.uplink.journal.Pos;
import com.myiot.edge.uplink.journal.Rec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 업링크 저널 (스펙 03 §7.1): 세그먼트, 보존, 용량 삭제, 커서, 되감기. */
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

    @Test
    void hourlySegmentsAndReadAcrossBoundary() throws Exception {
        try (Journal j = open(72, 0, null)) {
            assertEquals(Pos.START, j.head());
            Pos a = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            clock.addAndGet(3_600_000);
            Pos b = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(10));
            assertEquals(Journal.segmentName(T0), a.segment());
            assertNotEquals(a.segment(), b.segment());
            assertEquals(1, b.id());
            assertTrue(a.before(b));
            assertEquals(List.of(a.segment(), b.segment()), j.segments());
            assertTrue(Files.exists(dir.resolve(a.segment() + ".db")));
            List<Rec> all = j.read(Pos.START, 10);
            assertEquals(2, all.size());
            assertEquals(a, all.get(0).pos());
            assertEquals(b, all.get(1).pos());
            assertEquals(1, j.read(a, 10).size());
            assertEquals(b, j.head());
            assertEquals(2, j.countAfter(Pos.START, 100));
            assertEquals(10, j.bytesAfter(a));
        }
    }

    @Test
    void cursorAndUncommittedRowsSurviveReopen() throws Exception {
        Pos p;
        try (Journal j = open(72, 0, null)) {
            assertEquals(Pos.START, j.loadCursor());
            j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(5));
            p = j.append(clock.get(), "", Rec.KIND_SYS, bytes(5));
            j.saveCursor(p); // 세그먼트 커밋 → 커서 저장
            j.putMeta("bdSeq", "7");
        }
        try (Journal j = open(72, 0, null)) {
            assertEquals(p, j.loadCursor());
            assertEquals(p, j.head());
            assertEquals("7", j.meta("bdSeq"));
            assertEquals(0, j.read(p, 10).size());
            // 재기동 뒤에도 같은 세그먼트에 id가 이어진다
            Pos next = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(5));
            assertEquals(p.id() + 1, next.id());
        }
    }

    @Test
    void commitEvery500Rows() throws Exception {
        try (Journal j = open(72, 0, null)) {
            for (int i = 0; i < Journal.COMMIT_ROWS; i++) j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            // 다른 연결에서 보이면 커밋된 것이다
            try (var c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(Journal.segmentName(T0) + ".db"));
                 var rs = c.createStatement().executeQuery("SELECT COUNT(*) FROM msg")) {
                rs.next();
                assertEquals(Journal.COMMIT_ROWS, rs.getInt(1));
            }
        }
    }

    @Test
    void rewindGoesBackByTimeAcrossSegments() throws Exception {
        try (Journal j = open(72, 0, null)) {
            clock.set(T0 + 3_600_000 - 5_000); // 정각 5초 전
            Pos[] pos = new Pos[12];
            for (int i = 0; i < 12; i++) { // 1초에 1건, 6번째부터 다음 세그먼트
                pos[i] = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
                clock.addAndGet(1000);
            }
            assertNotEquals(pos[0].segment(), pos[11].segment());
            // 커서가 마지막 기록일 때 10초 되감으면 그 10초 전 기록부터 다시 보낸다
            long last = j.tsAt(pos[11]);
            Pos r = j.rewindTo(pos[11], last - 10_000);
            List<Rec> again = j.read(r, 100);
            assertEquals(11, again.size());
            assertEquals(pos[1], again.get(0).pos());
            // 3초 되감기는 같은 세그먼트 안에서 끝난다
            assertEquals(4, j.read(j.rewindTo(pos[11], last - 3_000), 100).size());
            assertEquals(pos[11], j.rewindTo(pos[11], last + 1));
            assertEquals(Pos.START, j.rewindTo(Pos.START, 0));
        }
    }

    @Test
    void retentionDeletesOldSegments() throws Exception {
        try (Journal j = open(2, 0, null)) {
            Pos a = j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            j.saveCursor(a);
            clock.addAndGet(3_600_000);
            j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            clock.addAndGet(3_600_000);
            j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            assertEquals(a, j.maintain(a)); // 아직 2시간 안
            assertEquals(3, j.segments().size());
            clock.addAndGet(3_600_000);
            j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1));
            Pos c = j.maintain(a);
            assertEquals(3, j.segments().size());
            assertFalse(Files.exists(dir.resolve(a.segment() + ".db")));
            assertEquals(new Pos(j.segments().get(0), 0), c); // 커서는 다음 세그먼트 앞으로
            assertEquals(0, j.droppedTotal()); // 지운 세그먼트는 다 보낸 것이었다
        }
    }

    @Test
    void capacityDropsOldestAndCountsUnsent() throws Exception {
        AtomicReference<Double> used = new AtomicReference<>(0.5);
        try (Journal j = open(72, 0, used)) {
            for (int h = 0; h < 3; h++) {
                for (int i = 0; i < 4; i++) j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(100));
                clock.addAndGet(3_600_000);
            }
            Pos cursor = new Pos(j.segments().get(0), 1); // 첫 세그먼트 4건 중 1건만 보냈다
            assertEquals(cursor, j.maintain(cursor));
            used.set(0.96); // 파티션 95% 초과 → 쓰는 중인 세그먼트만 남을 때까지 오래된 것부터 삭제
            String second = j.segments().get(1);
            String last = j.segments().get(2);
            Pos c = j.maintain(cursor);
            assertEquals(List.of(last), j.segments());
            assertEquals(new Pos(last, 0), c);
            assertEquals(3 + 4, j.droppedTotal());
            assertFalse(Files.exists(dir.resolve(second + ".db")));
            // 서비스는 계속된다
            assertNotNull(j.append(clock.get(), "PLC-03", Rec.KIND_DATA, bytes(1)));
            assertEquals(4, j.read(c, 100).size() - 1);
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
            j.maintain(Pos.START);
            assertTrue(j.segments().size() < 3);
            assertTrue(j.droppedTotal() >= 20);
        }
    }
}
