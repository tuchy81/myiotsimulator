package com.myiot.site.bridge;

/**
 * Kafka 장애 규칙 (스펙 04 §5.2, 스펙 00 §6.4): produce가 offlineAfterMs 넘게 성공하지 못하면 STATE offline,
 * 회복(성공, 그 뒤 실패 없음)이 recoverAfterMs 유지되면 online.
 * "성공하지 못함"은 실패 응답뿐 아니라 응답 없이 밀려 있는 것도 포함한다(브로커가 끊기면 실패 응답은 타임아웃 뒤에야 온다).
 * 시각은 모두 호출자가 준다(시험 가능).
 */
public final class KafkaHealthRule {
    private final long offlineAfterMs;
    private final long recoverAfterMs;
    private boolean online = true;
    private int outstanding;
    /** 마지막 성공 뒤 보낼 것이 생긴 시각. NONE이면 밀린 것 없음. */
    private long troubleSince = NONE;
    private boolean failedSinceSuccess;
    private long recoveredSince = NONE;
    private static final long NONE = Long.MIN_VALUE;

    public KafkaHealthRule(long offlineAfterMs, long recoverAfterMs) {
        this.offlineAfterMs = offlineAfterMs;
        this.recoverAfterMs = recoverAfterMs;
    }

    public synchronized void sendStarted(long now) {
        outstanding++;
        if (troubleSince == NONE) troubleSince = now;
    }

    public synchronized void sendSucceeded(long now) {
        outstanding = Math.max(0, outstanding - 1);
        failedSinceSuccess = false;
        troubleSince = outstanding > 0 ? now : NONE;
        if (!online && recoveredSince == NONE) recoveredSince = now;
    }

    public synchronized void sendFailed(long now) {
        outstanding = Math.max(0, outstanding - 1);
        failedSinceSuccess = true;
        if (troubleSince == NONE) troubleSince = now;
        recoveredSince = NONE;
    }

    /** 현재 판정. true = online. 주기적으로 부른다. */
    public synchronized boolean evaluate(long now) {
        boolean stuck = troubleSince != NONE && now - troubleSince >= offlineAfterMs;
        if (online) {
            if (stuck) {
                online = false;
                recoveredSince = NONE;
            }
        } else {
            if (stuck) recoveredSince = NONE;
            else if (recoveredSince != NONE && !failedSinceSuccess && now - recoveredSince >= recoverAfterMs) {
                online = true;
                recoveredSince = NONE;
            }
        }
        return online;
    }

    public synchronized boolean isOnline() { return online; }
}
