package com.myiot.hub;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.hub.common.RateTracker;
import com.myiot.hub.common.Uuid7;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HubUnitTest {
    @Test
    void uuid7() {
        UUID a = Uuid7.next();
        assertEquals(7, a.version());
        assertEquals(2, a.variant());
        assertTrue(Math.abs((a.getMostSignificantBits() >>> 16) - System.currentTimeMillis()) < 5_000);
    }

    @Test
    void rateTracker() {
        RateTracker r = new RateTracker();
        r.add("S", 3);
        r.add("S", 2);
        assertEquals(5, r.sum("S", 1));
        assertEquals(60, r.series("S").size());
        assertEquals(0, r.sum("X", 60));
    }
}
