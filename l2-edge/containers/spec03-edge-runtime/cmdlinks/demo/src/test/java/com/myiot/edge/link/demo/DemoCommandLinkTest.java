package com.myiot.edge.link.demo;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.linktck.CmdlinkTck;
import com.myiot.edge.linktck.HandshakeScenarios;
import com.myiot.edge.linktck.Harness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** demo 명령 링크: 필드 I/O 규칙, 설정 오류, 핸드셰이크 5종 (C04와 같은 판정 코드, cmdlink-tck HandshakeScenarios). */
class DemoCommandLinkTest {
    static EdgeConfig.Device device() throws Exception {
        return Yaml.read(Files.readString(Path.of("src/tck/command.yaml")), EdgeConfig.Device.class);
    }

    static CommandLink link(EdgeConfig.Device d, String endpoint, Map<String, Object> params) {
        return new DemoCommandLinkFactory().create(CmdlinkTck.context(d, endpoint, d.command().base(), params, null));
    }

    @Test
    void fieldIoAndConfigErrors() throws Exception {
        EdgeConfig.Device d = device();
        assertEquals("demo", new DemoCommandLinkFactory().name());
        assertEquals("1", new DemoCommandLinkFactory().spiVersion());
        CommandLink bad = link(d, "tcp://x:1", Map.of());
        LinkException e = assertThrows(LinkException.class, bad::connect);
        assertEquals("config", e.reason());
        assertFalse(bad.health().connected());
        assertThrows(LinkException.class, () -> link(d, "demo://x", Map.of("target", "nope")).connect());

        CommandLink l = link(d, "demo://unit-1", Map.of("initial", 240.0));
        assertThrows(LinkException.class, () -> l.read(CommandField.CMD_ACK), "연결 전");
        l.connect();
        assertTrue(l.health().connected());
        assertEquals("2.0.0", l.health().linkVersion());
        assertEquals(false, l.read(CommandField.CMD_ACK));
        assertEquals(0, l.read(CommandField.CMD_REASON));
        assertEquals(240.0, l.readTag("weld/current_sp"));
        assertEquals("config", assertThrows(LinkException.class, () -> l.write(CommandField.CMD_DONE, true)).reason(), "PLC 쪽 필드는 쓰지 않는다");
        assertThrows(LinkException.class, () -> l.readTag("unknown"));
        l.close();
        l.close();
    }

    @Test
    void passesTheFiveHandshakeScenarios() throws Exception {
        EdgeConfig.Device d = device();
        try (Harness h = new Harness.ParamsHarness()) {
            List<HandshakeScenarios.Outcome> out = HandshakeScenarios.run(h, d,
                    s -> new DemoCommandLinkFactory().create(CmdlinkTck.context(d, s.endpoint(), s.base(), s.params(), null)));
            assertEquals(5, out.size());
            for (HandshakeScenarios.Outcome o : out) assertTrue(o.pass(), o.scenario() + ": " + o.detail());
        }
    }
}
