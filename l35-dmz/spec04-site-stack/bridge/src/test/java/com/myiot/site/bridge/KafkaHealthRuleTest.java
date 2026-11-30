package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** Kafka 장애 규칙: 5초 넘게 produce 실패 → offline, 회복 10초 유지 → online (스펙 04 §5.2, S4-06). */
class KafkaHealthRuleTest {
    final KafkaHealthRule rule = new KafkaHealthRule(5000, 10000);

    @Test
    void staysOnlineWhileSendsSucceed() {
        for (long t = 0; t < 60_000; t += 100) {
            rule.sendStarted(t);
            rule.sendSucceeded(t + 20);
            assertTrue(rule.evaluate(t + 50));
        }
    }

    @Test
    void idleIsNotAFailure() {
        rule.sendStarted(0);
        rule.sendSucceeded(10);
        assertTrue(rule.evaluate(100_000));
    }

    @Test
    void pendingWithoutAckFor5sGoesOffline() {
        rule.sendStarted(1000);
        assertTrue(rule.evaluate(5999));
        assertFalse(rule.evaluate(6000));
    }

    @Test
    void failuresGoOfflineAfter5sNotBefore() {
        rule.sendStarted(0);
        rule.sendFailed(100);
        assertTrue(rule.evaluate(4000));
        rule.sendStarted(4000);
        rule.sendFailed(4100);
        assertFalse(rule.evaluate(5000));
    }

    @Test
    void shortBlipDoesNotGoOffline() {
        rule.sendStarted(0);
        rule.sendFailed(100);
        rule.sendStarted(2000);
        rule.sendSucceeded(2100);
        assertTrue(rule.evaluate(9000));
    }

    @Test
    void recoveryMustHold10s() {
        rule.sendStarted(0);
        assertFalse(rule.evaluate(5000));
        rule.sendSucceeded(7000); // 회복 시작
        assertFalse(rule.evaluate(16_999));
        assertTrue(rule.evaluate(17_000));
    }

    @Test
    void failureDuringRecoveryRestartsTheTimer() {
        rule.sendStarted(0);
        assertFalse(rule.evaluate(5000));
        rule.sendSucceeded(7000);
        rule.sendStarted(12_000);
        rule.sendFailed(12_500);
        assertFalse(rule.evaluate(17_500));
        rule.sendStarted(18_000);
        rule.sendSucceeded(18_100);
        assertFalse(rule.evaluate(28_000));
        assertTrue(rule.evaluate(28_100));
    }
}
