package com.myiot.edge.linkhost;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.cmdlink.LinkHealth;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 링크 로더의 SPI 경계, 핸드셰이크 시간 덮어쓰기, 값 정규화, 팩 디렉터리 검사. */
class CommandLinkLoaderTest {
    @Test
    void onlyTheSpiPackageComesFromTheHost() throws Exception {
        assertTrue(CommandLinkLoader.isSpiClass("com.myiot.edge.cmdlink.CommandLink"));
        assertFalse(CommandLinkLoader.isSpiClass("com.myiot.edge.cmdlink.opcua.OpcUaLink"), "하위 패키지(팩 코드)는 팩 로더에서");
        assertFalse(CommandLinkLoader.isSpiClass("com.myiot.contracts.Json"));
        ClassLoader spi = new CommandLinkLoader.SpiOnlyClassLoader();
        assertSame(CommandLink.class, spi.loadClass(CommandLink.class.getName()));
        assertThrows(ClassNotFoundException.class, () -> spi.loadClass("com.myiot.contracts.Json"));
        assertThrows(ClassNotFoundException.class, () -> spi.loadClass(CommandLinkLoader.class.getName()));
    }

    @Test
    void timingOverridesFromCommandParams() {
        LinkHandshake.Timing t = LinkHandshake.Timing.DEFAULT.with(Map.of("ackTimeoutMs", 500, "doneTimeoutMs", "3000"));
        assertEquals(500, t.ackTimeoutMs());
        assertEquals(3000, t.doneTimeoutMs());
        assertEquals(2000, LinkHandshake.Timing.DEFAULT.with(Map.of("ackTimeoutMs", -1)).ackTimeoutMs());
        assertEquals(2000, LinkHandshake.Timing.DEFAULT.with(null).ackTimeoutMs());
    }

    @Test
    void valuesAreNormalised() throws Exception {
        CommandLink l = new CommandLink() {
            @Override
            public void connect() { }

            @Override
            public void write(CommandField f, Object v) { }

            @Override
            public Object read(CommandField f) {
                return switch (f) {
                    case CMD_ACK -> 1;          // 정수로 와도 BOOL로
                    case CMD_REASON -> 70000;   // UINT16으로 자른다
                    case CMD_RESULT -> 245.5d;
                    default -> "x";
                };
            }

            @Override
            public Object readTag(String tag) { return true; }

            @Override
            public LinkHealth health() { return null; }

            @Override
            public void close() { }
        };
        assertTrue(LinkHandshake.bool(l, CommandField.CMD_ACK));
        assertEquals(70000 & 0xFFFF, LinkHandshake.u16(l, CommandField.CMD_REASON));
        assertEquals(245.5f, LinkHandshake.real(l, CommandField.CMD_RESULT));
        assertThrows(LinkException.class, () -> LinkHandshake.bool(l, CommandField.CMD_DONE));
        assertEquals(1.0, LinkHandshake.number("t", l.readTag("t")));
        assertThrows(LinkException.class, () -> LinkHandshake.number("t", "abc"));
    }

    @Test
    void packDirectoryChecks(@TempDir Path dir) throws Exception {
        assertThrows(java.io.IOException.class, () -> CommandLinkLoader.load(dir, "demo", "3.0.0"), "cmdlink.yaml 없음");
        Files.writeString(dir.resolve("cmdlink.yaml"), """
                apiVersion: iiot/v2
                kind: EdgeDriver
                name: demo
                version: 2.0.0
                spiVersion: "1"
                minCmdVer: 3.0.0
                review: { id: LNK-1, reviewers: 2 }
                """);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> CommandLinkLoader.load(dir, "demo", "3.0.0"));
        assertTrue(e.getMessage().contains("kind"), e.getMessage());
        Files.writeString(dir.resolve("cmdlink.yaml"), Files.readString(dir.resolve("cmdlink.yaml")).replace("EdgeDriver", "EdgeCommandLink"));
        e = assertThrows(IllegalStateException.class, () -> CommandLinkLoader.load(dir, "demo", "3.0.0"));
        assertTrue(e.getMessage().contains("connector.schema.json"), e.getMessage());
        Files.createDirectories(dir.resolve("schema"));
        Files.writeString(dir.resolve("schema/connector.schema.json"), "{}");
        assertThrows(java.io.IOException.class, () -> CommandLinkLoader.load(dir, "demo", "3.0.0"), "lib/ 없음");
    }
}
