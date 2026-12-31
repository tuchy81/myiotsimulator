package com.myiot.edge.uplink.flow;

import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;

/**
 * 실시간 샘플러 (B02). 모든 행은 저널에 쓰고, 실시간으로는 (장치, 태그 그룹)별 1/N만 보낸다. 나머지는 백필로 간다.
 * 다음은 N과 무관하게 즉시 보낸다:
 * <ul>
 * <li>Boolean·String(상태 값) 메트릭의 값 변화</li>
 * <li>quality 변화</li>
 * <li>alwaysLive 그룹</li>
 * <li>DBIRTH 직후 첫 행 (행 전체)</li>
 * </ul>
 * deferred 그룹은 N이 1보다 크면 실시간으로 보내지 않는다 (예외 조건만).
 * 엔진 실행기 한 스레드에서만 쓴다.
 */
public final class Sampler {
    /**
     * 선택 결과. all이면 행 전체(jid를 붙여 보낼 수 있다), 아니면 metrics만(jid 없이) 보낸다.
     * exceptions는 즉시 조건에 걸린 메트릭이다 (송신 윈도우가 가득 차 행 전체를 못 보낼 때 이것만 보낸다).
     */
    public record Pick(boolean all, List<Metric> metrics, List<Metric> exceptions) {
        public static final Pick NONE = new Pick(false, List.of(), List.of());

        public boolean none() {
            return !all && metrics.isEmpty();
        }
    }

    private final Map<String, Long> counters = new HashMap<>();
    private final Map<String, Object> lastValue = new HashMap<>();
    private final Map<String, Quality> lastQuality = new HashMap<>();
    private final Set<String> afterBirth = new HashSet<>();
    private volatile TagGroups groups;

    public Sampler(TagGroups groups) {
        this.groups = groups == null ? TagGroups.NONE : groups;
    }

    public void setGroups(TagGroups groups) {
        this.groups = groups == null ? TagGroups.NONE : groups;
    }

    /** DBIRTH를 보냈다: 그 장치의 다음 행은 전체를 즉시 보낸다. */
    public void birthed(String deviceId) {
        afterBirth.add(deviceId);
    }

    /**
     * 행 하나(한 수집 주기)에서 실시간으로 보낼 것을 고른다. 값·quality 이력은 divisor와 무관하게 늘 갱신한다.
     * 행의 메트릭에는 이름이 있다 (저널에는 alias가 없다).
     */
    public Pick pick(String deviceId, List<Metric> metrics, int divisor) {
        boolean first = afterBirth.remove(deviceId);
        Set<Metric> exceptions = new LinkedHashSet<>();
        Map<String, List<Metric>> byGroup = new HashMap<>();
        Map<String, TagGroups.Group> groupDefs = new HashMap<>();
        for (Metric m : metrics) {
            String key = deviceId + '\u0000' + m.getName();
            Quality q = SparkplugCodec.quality(m);
            Quality pq = lastQuality.put(key, q);
            Object v = m.getIsNull() ? null : SparkplugCodec.getValue(m);
            boolean stateType = m.getDatatype() == DataType.Boolean.getNumber() || m.getDatatype() == DataType.String.getNumber();
            boolean hadPrev = stateType && lastValue.containsKey(key);
            Object pv = stateType ? lastValue.put(key, v) : null;
            TagGroups.Group g = groups.of(m.getName());
            if (g.alwaysLive() || (pq != null && pq != q) || (hadPrev && !Objects.equals(pv, v))) {
                exceptions.add(m);
            }
            byGroup.computeIfAbsent(g.name(), k -> new ArrayList<>()).add(m);
            groupDefs.put(g.name(), g);
        }
        if (first || divisor <= 1) {
            // 그룹 카운터는 계속 센다 (단계가 바뀌어도 1/N 간격이 이어지게)
            byGroup.keySet().forEach(g -> counters.merge(deviceId + '\u0000' + g, 1L, Long::sum));
            return new Pick(true, metrics, List.copyOf(exceptions));
        }
        Set<Metric> chosen = new LinkedHashSet<>(exceptions);
        for (Map.Entry<String, List<Metric>> e : byGroup.entrySet()) {
            long n = counters.merge(deviceId + '\u0000' + e.getKey(), 1L, Long::sum);
            TagGroups.Group g = groupDefs.get(e.getKey());
            if (!g.deferred() && n % divisor == 0) chosen.addAll(e.getValue());
        }
        if (chosen.size() == metrics.size()) return new Pick(true, metrics, List.copyOf(exceptions));
        if (chosen.isEmpty()) return Pick.NONE;
        List<Metric> ordered = new ArrayList<>();
        for (Metric m : metrics) if (chosen.contains(m)) ordered.add(m);
        return new Pick(false, ordered, List.copyOf(exceptions));
    }
}
