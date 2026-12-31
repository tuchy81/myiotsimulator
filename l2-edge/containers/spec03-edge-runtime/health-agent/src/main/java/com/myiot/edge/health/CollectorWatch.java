package com.myiot.edge.health;

import com.myiot.contracts.payload.LocalConn;
import com.myiot.edge.common.CollectorApi;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 죽은 수집 서비스의 장치 연결 상태를 대신 내린다 (점검 B-03). 수집 호스트는 종료 훅에서 conn(false, "collector stopped")를 내지만
 * SIGKILL·OOM·호스트 정지처럼 훅이 돌지 못하면 retained conn(true)가 남는다 (계정 하나에 Will은 하나뿐이라 장치별 Will을 쓸 수 없다).
 * C05는 상태 파일 주기(5초)마다 수집 서비스 /internal/stats를 읽으므로, 한 드라이버가 {@link #THRESHOLD}회 연속(15초) 답하지 않으면
 * 그 드라이버 장치 모두에 conn(false, "collector unreachable")를 낸다 (retained, C05 계정의 conn/+ 쓰기).
 * 수집 서비스가 다시 답하면 대신 내기를 멈춘다. 다시 뜬 수집 서비스는 스스로 conn을 내므로 보통 할 일이 없고,
 * 죽지 않고 응답만 끊겼던 경우(conn을 다시 내지 않는다)에만 버스에 남은 값이 여전히 C05가 낸 것이면 응답의 장치 상태로 되돌린다.
 * 상태만 갖고 발행은 하지 않는다: {@link #observe}가 낼 메시지를 돌려준다.
 */
final class CollectorWatch {
    static final int THRESHOLD = 3;
    static final String REASON = "collector unreachable";

    private final Map<String, Integer> failures = new HashMap<>();
    private final Map<String, Set<String>> overridden = new HashMap<>();

    /**
     * 드라이버 하나의 폴링 결과 1회.
     *
     * @param driver 드라이버 이름 (서비스 collector-{driver})
     * @param deviceIds 커넥터 설정에서 그 드라이버가 맡은 장치
     * @param stats /internal/stats 응답. 답하지 않았으면 null
     * @param lastConn 장치 → 로컬 버스에서 마지막으로 본 conn (없으면 null)
     * @return 로컬 버스 local/v1/conn/{deviceId}에 retained로 낼 메시지 (없으면 빈 목록)
     */
    synchronized List<LocalConn> observe(String driver, List<String> deviceIds, CollectorApi.Stats stats,
                                         Function<String, LocalConn> lastConn, long now) {
        List<LocalConn> out = new ArrayList<>();
        if (stats == null) {
            int n = failures.merge(driver, 1, Integer::sum);
            if (n == THRESHOLD) {
                Set<String> mine = overridden.computeIfAbsent(driver, k -> new HashSet<>());
                for (String d : deviceIds) {
                    out.add(new LocalConn(d, false, now, REASON));
                    mine.add(d);
                }
            }
            return out;
        }
        failures.remove(driver);
        Set<String> mine = overridden.remove(driver);
        if (mine == null || stats.devices() == null) return out;
        for (CollectorApi.Device d : stats.devices()) {
            if (!mine.contains(d.deviceId())) continue;
            LocalConn last = lastConn.apply(d.deviceId());
            // 수집 서비스가 그 사이 스스로 conn을 냈으면 그것이 맞다. C05가 낸 값이 그대로 남아 있을 때만 되돌린다
            boolean stillMine = last == null || (!last.connected() && REASON.equals(last.reason()));
            if (stillMine) out.add(new LocalConn(d.deviceId(), d.connected(), now, d.connected() ? null : d.reason()));
        }
        return out;
    }

    /** 지금 대신 내리고 있는 드라이버 (헬스 상세용). */
    synchronized Set<String> unreachable() {
        return new HashSet<>(overridden.keySet());
    }

    synchronized int failures(String driver) {
        return failures.getOrDefault(driver, 0);
    }

    /** 설정에서 빠진 드라이버의 기록을 지운다. */
    synchronized void retain(Set<String> drivers) {
        failures.keySet().retainAll(drivers);
        overridden.keySet().retainAll(drivers);
    }
}
