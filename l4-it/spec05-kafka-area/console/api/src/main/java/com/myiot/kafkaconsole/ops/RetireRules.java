package com.myiot.kafkaconsole.ops;

/** 폐기 엣지의 키 정리 조건 (스펙 05 §6.6): 그 엣지의 lifecycle 에 7일 이상 사건이 없을 때만. 순수 함수만 둔다. */
public final class RetireRules {
    private RetireRules() {}

    /**
     * 정리할 수 없는 이유. 없으면 null.
     * @param lastEventTs 그 엣지의 마지막 lifecycle 사건 시각. 토픽에 남은 사건이 없으면 null (보존 기간 7일이 지나 지워진 것)
     * @param scanComplete lifecycle 토픽을 끝까지 읽었는지. 다 못 읽었으면 사건이 없다고 말할 수 없으므로 거부한다
     */
    public static String problem(Long lastEventTs, boolean scanComplete, long nowMs, long idleMs) {
        if (!scanComplete) return "lifecycle 토픽을 끝까지 읽지 못해 최근 사건이 없는지 확인할 수 없습니다. 잠시 뒤 다시 시도하세요";
        if (lastEventTs != null && nowMs - lastEventTs < idleMs) {
            return "이 엣지의 마지막 lifecycle 사건이 " + ((nowMs - lastEventTs) / 1000) + "초 전입니다. "
                    + (idleMs / 1000) + "초(" + (idleMs / 86_400_000L) + "일) 이상 사건이 없어야 정리할 수 있습니다";
        }
        return null;
    }

    /** 이 key 가 그 엣지의 것인지: `엣지` 또는 `엣지/장치`. 이름이 앞부분만 같은 다른 엣지(EDGE-1 과 EDGE-10)는 아니다. */
    public static boolean keyOfEdge(String key, String edge) {
        return key != null && edge != null && !edge.isBlank() && (key.equals(edge) || key.startsWith(edge + "/"));
    }
}
