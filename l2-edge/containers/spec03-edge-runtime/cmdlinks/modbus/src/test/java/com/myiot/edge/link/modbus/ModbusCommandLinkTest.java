package com.myiot.edge.link.modbus;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.linktck.CmdlinkTck;
import com.myiot.edge.linktck.Harness;
import com.myiot.edge.linktck.ModbusHarness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** modbus 명령 링크: 주소 계산(base + 오프셋, 계약 CommandArea와 같음), 워드 규칙, 설정 오류, 가짜 PLC(Modbus TCP)와 필드 I/O. */
class ModbusCommandLinkTest {
    static EdgeConfig.Device device() throws Exception {
        return Yaml.read(Files.readString(Path.of("src/tck/command.yaml")), EdgeConfig.Device.class);
    }

    @Test
    void addressesFollowTheCommandAreaMap() {
        assertEquals(2000 + CommandArea.HB_EDGE, ModbusCommandLink.address(2000, CommandField.HB_EDGE));
        assertEquals(2000 + CommandArea.CMD_VALUE, ModbusCommandLink.address(2000, CommandField.CMD_VALUE));
        assertEquals(2000 + CommandArea.CMD_REQ, ModbusCommandLink.address(2000, CommandField.CMD_REQ));
        assertEquals(2000 + CommandArea.CMD_RESULT, ModbusCommandLink.address(2000, CommandField.CMD_RESULT));
        int[] w = WordCodec.encodeFloat(245.0f);
        assertEquals(0x4375, w[0]); // 상위 워드 먼저 (수집 드라이버 WordCodec과 같은 벡터)
        assertEquals(245.0f, WordCodec.decode("Float", w));
        assertEquals(65536, WordCodec.decode("Int32", new int[] {1, 0}));
    }

    @Test
    void commandParamsOverrideDeviceParams() throws Exception {
        EdgeConfig.Device d = Yaml.read("""
                deviceId: PLC-04
                connector: modbus
                params: { host: 10.0.0.4, unitId: 3 }
                tags: [ { tag: t, type: Float, addr: "1" } ]
                command: { link: modbus, base: "2000", params: { unitId: 7 } }
                """, EdgeConfig.Device.class);
        Map<String, Object> m = ModbusCommandLink.merged(CmdlinkTck.context(d, null, "2000", d.command().params(), null));
        assertEquals("10.0.0.4", m.get("host"), "접속 값은 장치 params에서");
        assertEquals(7, m.get("unitId"), "같은 키는 command.params 우선");
    }

    @Test
    void configErrorsAndRefusedConnection() throws Exception {
        EdgeConfig.Device d = device();
        CommandLink badBase = new ModbusCommandLinkFactory().create(CmdlinkTck.context(d, d.endpoint(), "DB20", Map.of(), null));
        assertEquals("config", assertThrows(LinkException.class, badBase::connect).reason());
        CommandLink refused = new ModbusCommandLinkFactory().create(CmdlinkTck.context(d, "tcp://127.0.0.1:1", "2000", Map.of(), null));
        LinkException e = assertThrows(LinkException.class, refused::connect);
        assertNotEquals("config", e.reason());
        assertFalse(refused.health().connected());
        refused.close();
    }

    @Test
    void fieldIoAgainstFakeModbusPlc() throws Exception {
        EdgeConfig.Device d = device();
        try (ModbusHarness h = new ModbusHarness()) {
            Harness.Setup s = h.prepare(Harness.Fault.NONE, d);
            CommandLink l = new ModbusCommandLinkFactory().create(CmdlinkTck.context(d, s.endpoint(), s.base(), s.params(), null));
            l.connect();
            l.write(CommandField.HB_EDGE, 7);
            l.write(CommandField.CMD_VALUE, 250.5f);
            l.write(CommandField.CMD_REQ, false);
            assertEquals(false, l.read(CommandField.CMD_ACK));
            assertEquals(0, l.read(CommandField.CMD_REASON));
            assertInstanceOf(Float.class, l.read(CommandField.CMD_RESULT));
            assertEquals(140.0f, ((Number) l.readTag("weld/current_sp")).floatValue(), 1e-3); // 하네스 초기값 = min + (max-min)/4
            assertEquals("config", assertThrows(LinkException.class, () -> l.write(CommandField.CMD_ACK, true)).reason());
            l.close();
        }
    }
}
