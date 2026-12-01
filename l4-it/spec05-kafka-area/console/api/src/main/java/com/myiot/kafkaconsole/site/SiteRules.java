package com.myiot.kafkaconsole.site;

/** 사이트 폐기의 조건 (스펙 05 §6.3 사이트 폐기). 순수 함수만 둔다. */
public final class SiteRules {
    private SiteRules() {}

    /**
     * 폐기할 수 없는 이유. 없으면 null.
     * @param stopped        사이트가 중지 상태인지
     * @param inflowDelta    잠깐 간격을 두고 두 번 본 iiot.raw.{site} 끝 오프셋의 증가분
     * @param lastRecordAgeMs 마지막 레코드가 기록된 뒤 지난 시간 (레코드가 없으면 null)
     * @param quietMs        이 시간 동안 새 레코드가 없어야 "유입 0" 으로 본다
     */
    public static String decommissionProblem(boolean stopped, long inflowDelta, Long lastRecordAgeMs, long quietMs) {
        if (!stopped) return "먼저 사이트를 중지하세요. 중지한 사이트만 폐기할 수 있습니다";
        if (inflowDelta > 0) return "iiot.raw 에 아직 레코드가 들어오고 있습니다 (" + inflowDelta + "건 증가). 유입이 0 이 된 뒤 폐기하세요";
        if (lastRecordAgeMs != null && lastRecordAgeMs < quietMs) {
            return "iiot.raw 의 마지막 레코드가 " + (lastRecordAgeMs / 1000) + "초 전입니다. " + (quietMs / 1000) + "초 동안 유입이 없어야 합니다";
        }
        return null;
    }

    /** 가장 긴 보존 기간이 지나기 전인지 (지나기 전에 지우려면 사유와 승인이 필요하다). stoppedAt 을 모르면 지나지 않은 것으로 본다. */
    public static boolean beforeRetentionEnd(Long stoppedAtMs, long longestRetentionMs, long nowMs) {
        return stoppedAtMs == null || nowMs < stoppedAtMs + longestRetentionMs;
    }

    /** 보존 기간이 지나기 전의 폐기에 필요한 승인. 문제가 없으면 null. */
    public static String approvalProblem(boolean early, String requester, String approver) {
        if (!early) return null;
        if (approver == null || approver.isBlank()) return "가장 긴 보존 기간(30일)이 지나기 전입니다. 승인자를 지정하세요";
        if (approver.trim().equalsIgnoreCase(requester)) return "승인자는 요청자와 다른 사람이어야 합니다";
        return null;
    }
}
