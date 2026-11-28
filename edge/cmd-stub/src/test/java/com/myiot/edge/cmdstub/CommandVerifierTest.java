package com.myiot.edge.cmdstub;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.CmdStage;
import com.myiot.contracts.payload.CommandClaims;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CommandVerifierTest {
    final AtomicLong clock = new AtomicLong(1_795_400_020_000L);

    String jws(KeyPair kp, String id, String edge, long ttl) {
        long iat = clock.get() / 1000;
        return CommandJws.sign(new CommandClaims(id, "S1", edge, "D1", "t", "WRITE", 240.0, null, null, iat, iat + ttl, "op"), kp.getPrivate(), "k1");
    }

    @Test
    void acksAndRejections() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var v = new CommandVerifier(Map.of("k1", kp.getPublic()), "S1", "E1", "", clock::get);

        var ok = v.handle(jws(kp, "c1", "E1", 10));
        assertEquals(3, ok.size());
        assertEquals(CmdStage.VERIFIED, ok.get(2).stage());
        assertEquals(240.0, ok.get(2).readbackValue());

        assertEquals("E_DUP", v.handle(jws(kp, "c1", "E1", 10)).get(0).reasonCode());
        assertEquals("E_TARGET", v.handle(jws(kp, "c2", "E2", 10)).get(0).reasonCode());
        var sig = v.handle(jws(other, "c3", "E1", 10)).get(0);
        assertEquals("E_SIG", sig.reasonCode());
        assertEquals("c3", sig.commandId());
        String late = jws(kp, "c4", "E1", 1);
        clock.addAndGet(2000);
        assertEquals("E_EXPIRED", v.handle(late).get(0).reasonCode());
        assertEquals("E_SIG", v.handle("garbage").get(0).reasonCode());

        var forced = new CommandVerifier(Map.of("k1", kp.getPublic()), "S1", "E1", "E_LOCAL_DISABLED", clock::get);
        assertEquals("E_LOCAL_DISABLED", forced.handle(jws(kp, "c5", "E1", 10)).get(0).reasonCode());
    }
}
