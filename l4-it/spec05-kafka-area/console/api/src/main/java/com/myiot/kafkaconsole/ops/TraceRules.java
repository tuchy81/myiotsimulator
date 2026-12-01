package com.myiot.kafkaconsole.ops;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.kafka.common.utils.Utils;

/** 키 흐름 추적의 계산 (스펙 05 §6.7). 순수 함수만 둔다. */
public final class TraceRules {
    public static final int SEQ_MOD = 256;
    public static final int MAX_HEADERS = 200;
    public static final long WINDOW_MS = 3_600_000L;
    /** 추적 결과의 레코드 한 줄에 나올 수 있는 항목. 메트릭 이름과 값은 없다 (MUST). */
    public static final Set<String> RECORD_FIELDS = Set.of("partition", "offset", "timestamp", "msgType", "seq", "size", "brokerRecvTs",
            "collectDelayMs", "seqGap");

    /** seq 를 가진 레코드 하나 (같은 엣지의 다른 메시지를 채워 넣을 때도 쓴다). */
    public record SeqPoint(long timestamp, int seq) {}

    /** 건너뛴 곳: index 번째 레코드 앞에서 missing 개가 비었다. */
    public record Gap(int index, int missing) {}

    private TraceRules() {}

    /** key 가 들어가는 파티션. 브리지는 Kafka 기본 파티셔너를 쓴다: murmur2(key) mod 파티션 수. */
    public static int partitionFor(String key, int partitions) {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("key 를 지정하세요");
        if (partitions <= 0) throw new IllegalArgumentException("partitions must be > 0");
        return Utils.toPositive(Utils.murmur2(key.getBytes(StandardCharsets.UTF_8))) % partitions;
    }

    /** "엣지/장치" → 엣지. */
    public static String edgeOf(String key) {
        int i = key.indexOf('/');
        return i < 0 ? key : key.substring(0, i);
    }

    public static String deviceOf(String key) {
        int i = key.indexOf('/');
        return i < 0 ? null : key.substring(i + 1);
    }

    public static Integer parseSeq(String s) {
        try {
            return s == null ? null : Math.floorMod(Integer.parseInt(s.trim()), SEQ_MOD);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * seq 가 건너뛴 곳. Sparkplug 의 seq 는 엣지 노드 단위로 0–255 를 돈다. 그래서 같은 엣지의 다른 메시지(다른 장치의 데이터,
     * 헬스로 가는 노드 데이터)가 사이에 끼면 이 key 만 봐서는 건너뛴 것처럼 보인다. others 에 그런 메시지의 seq 를 주면
     * 두 레코드 사이의 시간에 있고 빈 seq 범위에 드는 것만큼은 건너뛴 것으로 세지 않는다.
     * BIRTH 는 seq 를 다시 시작하므로 그 앞은 보지 않는다.
     * @param own 시각 오름차순
     * @param restartAt own 의 index 가운데 seq 가 다시 시작하는 레코드 (DBIRTH·NBIRTH)
     */
    public static List<Gap> seqGaps(List<SeqPoint> own, List<SeqPoint> others, Set<Integer> restartAt) {
        List<Gap> out = new ArrayList<>();
        for (int i = 1; i < own.size(); i++) {
            if (restartAt != null && restartAt.contains(i)) continue;
            SeqPoint a = own.get(i - 1), b = own.get(i);
            int missing = Math.floorMod(b.seq() - a.seq() - 1, SEQ_MOD);
            if (missing == 0) continue;
            int explained = 0;
            if (others != null) {
                for (SeqPoint o : others) {
                    if (o.timestamp() < a.timestamp() || o.timestamp() > b.timestamp()) continue;
                    int d = Math.floorMod(o.seq() - a.seq(), SEQ_MOD);
                    if (d >= 1 && d <= missing) explained++;
                }
            }
            if (missing - explained > 0) out.add(new Gap(i, missing - explained));
        }
        return out;
    }
}
