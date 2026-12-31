package com.myiot.edge.linktck;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.cmdlink.LinkHealth;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 핸드셰이크 5종 자체 시험: 정상 링크는 통과, 규칙을 어기는 링크는 걸린다. */
class HandshakeScenariosTest {
    static final EdgeConfig.Device DEV = Yaml.read("""
            deviceId: PLC-03
            connector: x
            endpoint: mem://plc
            tags:
              - { tag: weld/current_sp, type: Float, addr: sp }
            command:
              link: mem
              base: area
              whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
            """, EdgeConfig.Device.class);

    /** 메모리 안 FakePlc 하네스. */
    static final class MemHarness extends Harness.FakePlcHarness {
        @Override
        protected String start(EdgeConfig.Device dev) {
            return "mem://plc";
        }

        @Override
        public void close() { }
    }

    @Test
    void correctLinkPassesAllFive() {
        try (MemHarness h = new MemHarness()) {
            List<HandshakeScenarios.Outcome> out = HandshakeScenarios.run(h, DEV, s -> h.plc.link());
            assertEquals(5, out.size());
            for (HandshakeScenarios.Outcome o : out) assertTrue(o.pass(), o.scenario() + ": " + o.detail());
            assertEquals(3, h.plc.executions, "S1, S4, S5 첫 명령만 실행된다 (S5 재전송은 실행 안 함)");
        }
    }

    @Test
    void linkThatLosesWritesFails() {
        try (MemHarness h = new MemHarness()) {
            // CMD_VALUE를 버리는 링크: PLC는 0을 받아 범위 밖 NAK → 수락 시나리오 실패
            List<HandshakeScenarios.Outcome> out = HandshakeScenarios.run(h, DEV, s -> new CommandLink() {
                final CommandLink in = h.plc.link();

                @Override
                public void connect() throws LinkException { in.connect(); }

                @Override
                public void write(CommandField f, Object v) throws LinkException { if (f != CommandField.CMD_VALUE) in.write(f, v); }

                @Override
                public Object read(CommandField f) throws LinkException { return in.read(f); }

                @Override
                public Object readTag(String t) throws LinkException { return in.readTag(t); }

                @Override
                public LinkHealth health() { return in.health(); }

                @Override
                public void close() { }
            });
            assertFalse(out.get(0).pass(), out.get(0).detail());
        }
    }
}
