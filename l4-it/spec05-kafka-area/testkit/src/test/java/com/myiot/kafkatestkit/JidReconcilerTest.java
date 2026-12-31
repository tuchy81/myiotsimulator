package com.myiot.kafkatestkit;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.payload.JidRanges;
import java.util.List;
import org.junit.jupiter.api.Test;

/** B02 jid 대조 (유실 판정) 단위 테스트. */
class JidReconcilerTest {

    @Test
    void noLossWhenAllSeenEvenWithDuplicates() {
        JidReconciler r = new JidReconciler();
        r.addExpectedLine("1001-1050,1063");
        r.addSeen("1001-1030");
        r.addSeen("1031-1050,1063");
        r.addSeen("1020-1025");          // 재전송 (F16: 중복만)
        r.addSeen(null);                  // 1.0 브리지·DBIRTH: jid 없음
        JidReconciler.Report rep = r.report();
        assertTrue(rep.lossFree());
        assertEquals(51, rep.expectedCount());
        assertEquals(51, rep.seenCount());
        assertEquals(6, rep.duplicates());
        assertEquals(1, rep.recordsWithoutJid());
        assertEquals(4, rep.seenRecords());
    }

    @Test
    void reportsMissingRanges() {
        JidReconciler r = new JidReconciler();
        r.addExpectedLine("# journal-inspect --export-jids");
        r.addExpectedLine("jid,ts,kind");            // 머리줄은 건너뛴다
        r.addExpectedLine("1,1795400000000,data");    // CSV 첫 칸
        r.addExpectedLine("2");
        r.addExpectedLine("3-10 20-25   # 공백 구분도 된다");
        r.addSeen("1-4");
        r.addSeen("8");
        r.addSeen("21-22,30");
        JidReconciler.Report rep = r.report();
        assertFalse(rep.lossFree());
        assertEquals("5-7,9-10,20,23-25", JidRanges.format(rep.missing()));
        assertEquals(9, rep.missingCount());
        assertEquals("30", JidRanges.format(rep.extra()));
    }

    @Test
    void subtractEdgeCases() {
        assertEquals("", JidRanges.format(JidReconciler.subtract(List.of(new long[] {1, 5}), List.of(new long[] {0, 9}))));
        assertEquals("1-5", JidRanges.format(JidReconciler.subtract(List.of(new long[] {1, 5}), List.of())));
        assertEquals("1,5", JidRanges.format(JidReconciler.subtract(List.of(new long[] {1, 5}), List.of(new long[] {2, 4}))));
        assertEquals("1-2,9-10", JidRanges.format(JidReconciler.subtract(List.of(new long[] {1, 10}),
                List.of(new long[] {3, 4}, new long[] {5, 8}))));
        assertEquals("10-12", JidRanges.format(JidReconciler.subtract(List.of(new long[] {1, 3}, new long[] {10, 12}),
                List.of(new long[] {1, 3}))));
    }
}
