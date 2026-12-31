package com.myiot.kafkatestkit;

import com.myiot.contracts.payload.JidRanges;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Kafka jid 대조 (구현 사양서 B02 "시험 도구 보강"). 엣지 journal-inspect 가 내보낸 jid 목록(기대)과
 * iiot.raw.{site} 레코드 헤더 jid 에서 본 범위(실제)를 비교해 빠진 jid 를 찾는다. 유실 판정 = 빠진 jid 0건.
 * 같은 jid 가 여러 번 보이는 것(재전송)은 중복일 뿐 유실이 아니다 (F16 "중복만").
 */
final class JidReconciler {
    private static final Pattern RANGE_LINE = Pattern.compile("^[0-9\\s,\\-]+$");
    private static final Pattern NUMBER = Pattern.compile("^[0-9]+$");

    private final List<long[]> expected = new ArrayList<>();
    private final List<long[]> seen = new ArrayList<>();
    private long seenRecords;
    private long recordsWithoutJid;

    /** 결과. missing·extra 는 병합된 닫힌 구간 목록. */
    record Report(long expectedCount, long seenCount, long seenTotal, long duplicates, List<long[]> missing, long missingCount,
                  List<long[]> extra, long extraCount, long seenRecords, long recordsWithoutJid) {
        boolean lossFree() { return missingCount == 0; }
    }

    /**
     * 내보낸 파일 한 줄. 허용 형식:
     * <ul>
     *   <li>범위 목록 "1001-1050,1063" (JidRanges.format) 또는 숫자 하나</li>
     *   <li>CSV·공백 구분의 첫 칸이 jid 인 줄 (그 밖의 칸은 무시)</li>
     *   <li>'#' 뒤는 주석, 숫자로 시작하지 않는 줄(머리줄)은 건너뛴다</li>
     * </ul>
     * @return 읽은 jid 범위 수 (건너뛴 줄이면 0)
     */
    int addExpectedLine(String line) {
        int hash = line.indexOf('#');
        String s = (hash >= 0 ? line.substring(0, hash) : line).trim();
        if (s.isEmpty()) return 0;
        List<long[]> r;
        if (RANGE_LINE.matcher(s).matches()) {
            r = JidRanges.parse(s.replaceAll("\\s+", ","));
        } else {
            String first = s.split("[,;\\t ]+", 2)[0];
            if (!NUMBER.matcher(first).matches()) return 0;
            long j = Long.parseLong(first);
            r = List.<long[]>of(new long[] {j, j});
        }
        expected.addAll(r);
        return r.size();
    }

    void addExpected(String ranges) {
        expected.addAll(JidRanges.parse(ranges));
    }

    /** iiot.raw 레코드 한 건의 jid 헤더 값 (없으면 null: 1.0 엣지·브리지 또는 DBIRTH). */
    void addSeen(String jidHeader) {
        seenRecords++;
        if (jidHeader == null || jidHeader.isBlank()) {
            recordsWithoutJid++;
            return;
        }
        seen.addAll(JidRanges.parse(jidHeader));
    }

    Report report() {
        List<long[]> exp = JidRanges.merge(expected);
        List<long[]> got = JidRanges.merge(seen);
        List<long[]> missing = subtract(exp, got);
        List<long[]> extra = subtract(got, exp);
        long total = 0;
        for (long[] r : seen) total += r[1] - r[0] + 1;
        long distinct = JidRanges.count(got);
        return new Report(JidRanges.count(exp), distinct, total, total - distinct, missing, JidRanges.count(missing), extra,
                JidRanges.count(extra), seenRecords, recordsWithoutJid);
    }

    /** a − b. 둘 다 정렬·병합된 구간 목록. */
    static List<long[]> subtract(List<long[]> a, List<long[]> b) {
        List<long[]> out = new ArrayList<>();
        int j = 0;
        for (long[] r : a) {
            long lo = r[0];
            long hi = r[1];
            while (j < b.size() && b.get(j)[1] < lo) j++;
            int k = j;
            while (lo <= hi && k < b.size() && b.get(k)[0] <= hi) {
                long[] x = b.get(k);
                if (x[0] > lo) out.add(new long[] {lo, x[0] - 1});
                lo = Math.max(lo, x[1] + 1);
                k++;
            }
            if (lo <= hi) out.add(new long[] {lo, hi});
        }
        return out;
    }
}
