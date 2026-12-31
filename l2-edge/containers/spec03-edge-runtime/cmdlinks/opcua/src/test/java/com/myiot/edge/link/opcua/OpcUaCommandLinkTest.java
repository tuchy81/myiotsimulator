package com.myiot.edge.link.opcua;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.linktck.CmdlinkTck;
import com.myiot.edge.linktck.Harness;
import com.myiot.edge.linktck.OpcUaHarness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** opcua 명령 링크: 노드 이름 규칙(base + ."이름", 계약 CommandArea.node와 같음), 설정 오류, 가짜 PLC(OPC UA)와 필드 I/O. */
class OpcUaCommandLinkTest {
    static EdgeConfig.Device device() throws Exception {
        return Yaml.read(Files.readString(Path.of("src/tck/command.yaml")), EdgeConfig.Device.class);
    }

    @Test
    void nodeIdsFollowTheCommandAreaRule() {
        String base = "ns=3;s=\"DB20\".\"Cmd\"";
        assertEquals("ns=3;s=\"DB20\".\"Cmd\".\"CMD_REQ\"", OpcUaCommandLink.nodeId(base, CommandField.CMD_REQ));
        for (CommandField f : CommandField.values()) assertEquals(CommandArea.node(base, f.name()), OpcUaCommandLink.nodeId(base, f));
    }

    @Test
    void configErrors() throws Exception {
        EdgeConfig.Device d = device();
        CommandLink http = new OpcUaCommandLinkFactory().create(CmdlinkTck.context(d, "http://x", d.command().base(), Map.of(), null));
        assertEquals("config", assertThrows(LinkException.class, http::connect).reason());
        CommandLink sec = new OpcUaCommandLinkFactory().create(CmdlinkTck.context(d, d.endpoint(), d.command().base(), Map.of("security", "basic256"), null));
        assertEquals("security", assertThrows(LinkException.class, sec::connect).reason());
        CommandLink refused = new OpcUaCommandLinkFactory().create(CmdlinkTck.context(d, d.endpoint(), d.command().base(), Map.of(), null));
        assertThrows(LinkException.class, refused::connect);
        assertFalse(refused.health().connected());
        refused.close();
    }

    @Test
    void fieldIoAgainstFakeOpcUaPlc() throws Exception {
        EdgeConfig.Device d = device();
        try (OpcUaHarness h = new OpcUaHarness()) {
            Harness.Setup s = h.prepare(Harness.Fault.NONE, d);
            CommandLink l = new OpcUaCommandLinkFactory().create(CmdlinkTck.context(d, s.endpoint(), s.base(), s.params(), null));
            l.connect();
            assertTrue(l.health().connected());
            l.write(CommandField.HB_EDGE, 7);
            l.write(CommandField.CMD_VALUE, 250.5f);
            l.write(CommandField.CMD_REQ, false);
            assertEquals(false, l.read(CommandField.CMD_ACK));
            assertEquals(0, l.read(CommandField.CMD_REASON));
            assertInstanceOf(Float.class, l.read(CommandField.CMD_RESULT));
            assertEquals(140.0f, ((Number) l.readTag("weld/current_sp")).floatValue(), 1e-3);
            l.close();
            assertFalse(l.health().connected());
        }
    }
}
