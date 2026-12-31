package com.myiot.edge.uplink;

import java.util.ArrayDeque;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 로컬 버스 PUBACK 보류 (B02, F14). 받은 메시지의 PUBACK을 저널 커밋 뒤로 미룬다.
 * C03이 커밋 전에 죽으면 PUBACK을 받지 못한 메시지를 Mosquitto가 영속 세션으로 다시 보낸다 (유실 0, 중복만).
 * 엔진 실행기 한 스레드에서만 쓴다.
 */
public final class LocalAckGate {
    private static final Logger log = LoggerFactory.getLogger(LocalAckGate.class);
    private final ArrayDeque<Runnable> pending = new ArrayDeque<>();
    private long released;

    /** 메시지를 처리하기 전에 그 PUBACK을 맡긴다. */
    public void hold(Runnable ack) {
        if (ack != null) pending.add(ack);
    }

    /** 커밋 직후: 맡아 둔 PUBACK을 받은 순서대로 보낸다. */
    public int release() {
        int n = 0;
        Runnable r;
        while ((r = pending.poll()) != null) {
            try {
                r.run();
            } catch (RuntimeException e) {
                log.warn("local PUBACK failed: {}", e.toString());
            }
            n++;
        }
        released += n;
        return n;
    }

    public int size() {
        return pending.size();
    }

    public long released() {
        return released;
    }
}
