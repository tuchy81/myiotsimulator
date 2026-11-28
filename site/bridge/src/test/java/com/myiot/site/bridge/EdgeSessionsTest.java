package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.myiot.contracts.MsgType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EdgeSessionsTest {
    static final BridgeProperties PROPS = new BridgeProperties("HHI-D01-P03", "mqtts://h:8883", "k:9092", "c", "k", "a", "t", 5, 10_000);
    MqttLink mqtt;
    EdgeSessions sessions;

    @BeforeEach
    void setUp() {
        mqtt = mock(MqttLink.class);
        when(mqtt.isConnected()).thenReturn(true);
        when(mqtt.publish(anyString(), any(), any())).thenReturn(new CompletableFuture<>());
        sessions = new EdgeSessions(PROPS, new BridgeEvents(), mqtt, new AlwaysLeader(), new SimpleMeterRegistry());
    }

    @Test
    void inOrderSequenceCausesNoRebirth() {
        sessions.onMessage(MsgType.NBIRTH, "E1", null, 0L, 3L);
        sessions.onMessage(MsgType.DBIRTH, "E1", "D1", 1L, null);
        for (long s = 2; s < 300; s++) sessions.onMessage(MsgType.DDATA, "E1", "D1", s % 256, null);
        assertEquals(0, sessions.get("E1").gapCount);
        verify(mqtt, never()).publish(anyString(), any(), any());
    }

    @Test
    void gapTriggersRateLimitedRebirth() {
        sessions.onMessage(MsgType.NBIRTH, "E1", null, 0L, 3L);
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 2L, null); // 1 누락
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 5L, null); // 3,4 누락 — 10초 제한으로 Rebirth 생략
        EdgeSession s = sessions.get("E1");
        assertEquals(2, s.gapCount);
        assertEquals(1, s.rebirthCount);
        verify(mqtt, times(1)).publish(eq("spBv1.0/HHI-D01-P03/NCMD/E1"), any(), any());
    }

    @Test
    void dataBeforeBirthRequestsRebirth() {
        sessions.onMessage(MsgType.DDATA, "E2", "D1", 7L, null);
        assertEquals(1, sessions.get("E2").rebirthCount);
    }

    @Test
    void staleNdeathIgnored() {
        sessions.onMessage(MsgType.NBIRTH, "E1", null, 0L, 4L);
        sessions.onMessage(MsgType.NDEATH, "E1", null, null, 3L);
        assertTrue(sessions.get("E1").online);
        sessions.onMessage(MsgType.NDEATH, "E1", null, null, 4L);
        assertFalse(sessions.get("E1").online);
    }
}
