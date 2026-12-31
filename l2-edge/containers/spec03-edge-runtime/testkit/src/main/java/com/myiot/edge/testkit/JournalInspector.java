package com.myiot.edge.testkit;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;

/**
 * 저널 검사기 (스펙 03 §11.2, B02). 세그먼트와 행 상태(또는 이전 형식의 커서)를 읽어 유실·중복·순서를 판정한다.
 *
 * <ul>
 * <li>세그먼트 안: id(jid) 빈틈(유실), 같은 기록의 반복(중복), 장치별 수집 시각 역전(순서).
 *     B02 형식(state 열)은 jid가 세그먼트를 넘어 이어지고, 재기동 때 10,000 단위 블록을 건너뛰므로
 *     블록 첫 번호(jid % 10000 == 1)로 넘어가는 빈틈은 유실로 세지 않는다.</li>
 * <li>B02 형식: state 0 미송신, 1 송신·미확인, 2 확인, 3 송신 완료(확인 불필요). 보낸 것 = state ≥ 1.
 *     이전 형식: 커서 위치와 아직 보내지 않은 건수</li>
 * <li>--export-jids PATH|-: data 행의 jid 목록을 CSV(jid,segment,ts_ms,device,state)로 내보낸다.
 *     P5 시험 도구가 Kafka 레코드의 jid 헤더와 대조한다 (B02 시험 도구 보강). 표준 출력에는 범위 요약.</li>
 * <li>--dump N: 판정 대신 기록을 풀어서 보여 준다 (메트릭 이름, 타입, 값, 수집 시각, Quality, engUnit).
 *     --segment(기본: 가장 최근), --from-id(기본: 끝에서 N건), --device, --kind(data·birth·conn·sys)로 고른다.
 *     저널에는 alias와 seq가 없다(보낼 때 붙인다, 스펙 03 §7.1). 값이 그대로 나오므로 개발·시험 환경에서만 쓴다.</li>
 * <li>--received: 사이트 스텁의 GET /received 결과(장치|메트릭|ts|횟수|재전송 횟수)와 맞춰 본다.
 *     커서 이전의 data 기록인데 스텁이 받지 못한 값이 유실이다. 두 번 이상 받은 값은 중복으로 센다 (재전송 중복은 허용).</li>
 * </ul>
 */
public final class JournalInspector {
    public record Report(int segments, long rows, long idGaps, long duplicates, long orderViolations, String cursor,
                         long pending, long expectedPoints, long lostPoints, long duplicatePoints, List<String> notes,
                         long unacked, long acked) {
        public boolean ok() {
            return idGaps == 0 && orderViolations == 0 && lostPoints == 0;
        }
    }

    private JournalInspector() {}

    public static Report inspect(Path dir, List<String> received) throws Exception {
        List<String> notes = new ArrayList<>();
        List<String> segs;
        try (Stream<Path> s = Files.list(dir)) {
            segs = s.map(p -> p.getFileName().toString()).filter(n -> n.matches("seg-\\d{10}\\.db"))
                    .map(n -> n.substring(0, n.length() - 3)).sorted().toList();
        }
        String curSeg = "";
        long curId = 0;
        if (Files.exists(dir.resolve("cursor.db"))) {
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("cursor.db"));
                 Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT segment, last_id FROM cursor WHERE name='sent'")) {
                if (rs.next()) {
                    curSeg = rs.getString(1);
                    curId = rs.getLong(2);
                }
            }
        } else {
            notes.add("cursor.db missing");
        }
        Map<String, long[]> recv = null; // key → {count, historical}
        if (received != null) {
            recv = new HashMap<>();
            for (String line : received) {
                String[] p = line.split("\\|");
                if (p.length < 5) continue;
                recv.put(p[0] + "|" + p[1] + "|" + p[2], new long[] {Long.parseLong(p[3]), Long.parseLong(p[4])});
            }
        }
        long rows = 0, gaps = 0, dups = 0, order = 0, pending = 0, expected = 0, lost = 0, dupPoints = 0, unacked = 0, acked = 0;
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (String seg : segs) {
            Set<String> seen = new HashSet<>();
            Map<String, Long> lastTs = new HashMap<>();
            long prevId = 0, segRows = 0;
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(seg + ".db"))) {
                boolean b02 = hasState(c);
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT id, ts_ms, device_id, kind, payload" + (b02 ? ", state" : ", -1")
                             + " FROM msg ORDER BY id")) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    long ts = rs.getLong(2);
                    String dev = rs.getString(3);
                    int kind = rs.getInt(4);
                    byte[] payload = rs.getBytes(5);
                    int state = rs.getInt(6);
                    segRows++;
                    if (prevId != 0 && id != prevId + 1) {
                        if (b02 && id % JID_BLOCK == 1) {
                            notes.add(seg + ": jid block skip " + prevId + " → " + id + " (restart)");
                        } else {
                            gaps += id - prevId - 1;
                            notes.add(seg + ": id gap " + prevId + " → " + id);
                        }
                    }
                    prevId = id;
                    if (kind == 1) {
                        String key = dev + "|" + ts + "|" + HexFormat.of().formatHex(md.digest(payload), 0, 8);
                        if (!seen.add(key)) dups++;
                        Long lt = lastTs.put(dev, ts);
                        if (lt != null && ts < lt) {
                            order++;
                            if (order <= 5) notes.add(seg + "#" + id + ": " + dev + " ts went back " + lt + " → " + ts);
                        }
                    }
                    boolean sent = b02 ? state >= 1 : seg.compareTo(curSeg) < 0 || (seg.equals(curSeg) && id <= curId);
                    if (!sent) pending++;
                    if (state == 1) unacked++;
                    if (state == 2) acked++;
                    if (recv != null && kind == 1 && sent) {
                        for (Payload.Metric m : Payload.parseFrom(payload).getMetricsList()) {
                            expected++;
                            long[] r = recv.get(dev + "|" + m.getName() + "|" + m.getTimestamp());
                            if (r == null) {
                                lost++;
                                if (lost <= 5) notes.add("lost: " + seg + "#" + id + " " + dev + " " + m.getName() + " ts=" + m.getTimestamp());
                            } else if (r[0] > 1) {
                                dupPoints++;
                            }
                        }
                    }
                }
                }
            }
            rows += segRows;
            notes.add(seg + ": " + segRows + " rows");
        }
        return new Report(segs.size(), rows, gaps, dups, order, curSeg.isEmpty() ? "START" : curSeg + "#" + curId, pending,
                expected, lost, dupPoints, notes, unacked, acked);
    }

    /** B02 jid 예약 블록 (uplink Journal.JID_BLOCK와 같은 값). */
    static final long JID_BLOCK = 10_000;

    static boolean hasState(Connection c) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(msg)")) {
            while (rs.next()) if ("state".equals(rs.getString("name"))) return true;
        }
        return false;
    }

    /** data 행의 jid 목록 (jid 순). 각 원소는 "jid,segment,ts_ms,device,state" (이전 형식은 state -1). */
    public static List<String> jidList(Path dir) throws Exception {
        List<String> out = new ArrayList<>();
        List<String> segs;
        try (Stream<Path> s = Files.list(dir)) {
            segs = s.map(p -> p.getFileName().toString()).filter(n -> n.matches("seg-\\d{10}\\.db"))
                    .map(n -> n.substring(0, n.length() - 3)).sorted().toList();
        }
        for (String seg : segs) {
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(seg + ".db"))) {
                boolean b02 = hasState(c);
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT id, ts_ms, device_id" + (b02 ? ", state" : ", -1") + " FROM msg WHERE kind = 1 ORDER BY id")) {
                    while (rs.next()) out.add(rs.getLong(1) + "," + seg + "," + rs.getLong(2) + "," + rs.getString(3) + "," + rs.getInt(4));
                }
            }
        }
        return out;
    }

    static final List<String> KINDS = List.of("?", "data", "birth", "conn", "sys");

    /**
     * 기록을 사람이 읽을 수 있게 푼다 (--dump). segment가 null이면 가장 최근 세그먼트, fromId가 0이면 조건에 맞는 마지막 limit건.
     * device·kind가 null이면 가리지 않는다.
     */
    public static List<String> dump(Path dir, String segment, long fromId, int limit, String device, Integer kind) throws Exception {
        List<String> segs;
        try (Stream<Path> s = Files.list(dir)) {
            segs = s.map(p -> p.getFileName().toString()).filter(n -> n.matches("seg-\\d{10}\\.db"))
                    .map(n -> n.substring(0, n.length() - 3)).sorted().toList();
        }
        if (segs.isEmpty()) return List.of("no segments in " + dir);
        String seg = segment == null ? segs.get(segs.size() - 1) : segment.replaceFirst("\\.db$", "");
        if (!segs.contains(seg)) return List.of("no such segment " + seg + " (have " + segs + ")");
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (device != null) where.append(" AND device_id = ?");
        if (kind != null) where.append(" AND kind = ").append(kind.intValue());
        String sql = fromId > 0
                ? "SELECT id, ts_ms, device_id, kind, payload FROM msg" + where + " AND id >= " + fromId + " ORDER BY id LIMIT " + limit
                : "SELECT * FROM (SELECT id, ts_ms, device_id, kind, payload FROM msg" + where + " ORDER BY id DESC LIMIT " + limit + ") ORDER BY id";
        List<String> out = new ArrayList<>();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(seg + ".db"));
             java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
            if (device != null) ps.setString(1, device);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int k = rs.getInt(4);
                    byte[] payload = rs.getBytes(5);
                    out.add(String.format("%s#%d  %s  kind=%d(%s)  device=%s  %dB", seg, rs.getLong(1), Instant.ofEpochMilli(rs.getLong(2)),
                            k, k >= 1 && k < KINDS.size() ? KINDS.get(k) : "?", rs.getString(3).isEmpty() ? "-" : rs.getString(3), payload.length));
                    Payload p;
                    try {
                        p = Payload.parseFrom(payload);
                    } catch (Exception e) {
                        out.add("    (payload를 풀 수 없음: " + e.getMessage() + ")");
                        continue;
                    }
                    if (p.hasSeq()) out.add("    ! seq=" + p.getSeq() + " 가 저장돼 있다 (저널에는 없어야 한다)");
                    for (Payload.Metric m : p.getMetricsList()) out.add("    " + describe(m));
                }
            }
        }
        if (out.isEmpty()) out.add(seg + ": 조건에 맞는 기록이 없다");
        return out;
    }

    /** 메트릭 1개: 이름, 타입, 값, 수집 시각, 속성. */
    static String describe(Payload.Metric m) {
        DataType t = DataType.forNumber(m.getDatatype());
        Object v = SparkplugCodec.getValue(m);
        StringBuilder sb = new StringBuilder(String.format("%-28s %-8s %-14s", m.hasName() ? m.getName() : "(이름 없음)",
                t == null ? String.valueOf(m.getDatatype()) : t.name(), v == null ? "null" : String.valueOf(v)));
        if (m.hasTimestamp()) sb.append(' ').append(Instant.ofEpochMilli(m.getTimestamp()));
        if (m.hasProperties()) {
            if (m.getProperties().getKeysList().contains(SparkplugCodec.PROP_QUALITY)) sb.append(" quality=").append(SparkplugCodec.quality(m));
            String unit = SparkplugCodec.engUnit(m);
            if (unit != null) sb.append(" engUnit=").append(unit);
        }
        if (m.hasAlias()) sb.append(" ! alias=").append(m.getAlias());
        if (m.getIsHistorical()) sb.append(" is_historical");
        return sb.toString().stripTrailing();
    }

    static List<String> readLines(String fileOrUrl) throws Exception {
        if (fileOrUrl.startsWith("http://") || fileOrUrl.startsWith("https://")) {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(URI.create(fileOrUrl).toURL().openStream(), StandardCharsets.UTF_8))) {
                return r.lines().toList();
            }
        }
        return Files.readAllLines(Path.of(fileOrUrl));
    }

    static int main(String[] a) throws Exception {
        String dir = TestkitApplication.arg(a, "dir", "/var/lib/iiot/buffer");
        String received = TestkitApplication.arg(a, "received", null);
        String dump = TestkitApplication.arg(a, "dump", null);
        String export = TestkitApplication.arg(a, "export-jids", null);
        if (export != null) {
            List<String> jids = jidList(Path.of(dir));
            List<String> lines = new ArrayList<>();
            lines.add("jid,segment,ts_ms,device,state");
            lines.addAll(jids);
            if (export.equals("-")) lines.forEach(System.out::println);
            else Files.write(Path.of(export), lines);
            List<Long> ids = new ArrayList<>();
            for (String l : jids) ids.add(Long.parseLong(l.substring(0, l.indexOf(','))));
            System.err.printf("data rows=%d jid ranges=%s%n", ids.size(), com.myiot.contracts.payload.JidRanges.format(
                    com.myiot.contracts.payload.JidRanges.compress(ids)));
            return 0;
        }
        if (dump != null) {
            String kindArg = TestkitApplication.arg(a, "kind", null);
            Integer kind = null;
            if (kindArg != null) {
                int i = KINDS.indexOf(kindArg);
                kind = i >= 1 ? i : Integer.parseInt(kindArg);
            }
            dump(Path.of(dir), TestkitApplication.arg(a, "segment", null), Long.parseLong(TestkitApplication.arg(a, "from-id", "0")),
                    Integer.parseInt(dump), TestkitApplication.arg(a, "device", null), kind).forEach(System.out::println);
            return 0;
        }
        Report r = inspect(Path.of(dir), received == null ? null : readLines(received));
        r.notes().forEach(n -> System.out.println("  " + n));
        System.out.printf("segments=%d rows=%d cursor=%s pending=%d unacked=%d acked=%d%n", r.segments(), r.rows(), r.cursor(), r.pending(),
                r.unacked(), r.acked());
        System.out.printf("journal: idGaps(loss)=%d duplicates=%d orderViolations=%d%n", r.idGaps(), r.duplicates(), r.orderViolations());
        if (received != null) {
            System.out.printf("delivery: expectedPoints=%d lost=%d receivedMoreThanOnce=%d%n", r.expectedPoints(), r.lostPoints(), r.duplicatePoints());
        }
        System.out.println(r.ok() ? "RESULT: OK (loss 0)" : "RESULT: FAIL");
        return r.ok() ? 0 : 1;
    }
}
