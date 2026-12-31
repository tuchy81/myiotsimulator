package com.myiot.edge.testkit;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.connector.ConnectorSchema;
import com.myiot.contracts.edgeconfig.EdgeConfigValidator;
import com.myiot.edge.common.ConnectorFiles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * 계약 2.0 일괄 전환 (B16-1·2·3·11): 이 파트의 커넥터 파일·TCK 예시가 v2 구조 검사와 공식 팩 스키마를 통과하고,
 * 옛 하드코딩 검사(opcua endpoint, modbus 주소, lora 브로커)가 공식 팩 스키마에 옮겨져 있는지 본다.
 * 로컬 버스 기본 ACL에 쓰기 대행 토픽이 없는지도 본다 (INTERFACES-v2.3 §6).
 */
class Contract20FilesTest {
    static final Path SPEC = Path.of("..");
    static final Map<String, Path> SCHEMAS = Map.of(
            "opcua", SPEC.resolve("drivers/opcua/src/driver/schema/connector.schema.json"),
            "modbus", SPEC.resolve("drivers/modbus/src/driver/schema/connector.schema.json"),
            "lora", SPEC.resolve("drivers/lora/src/driver/schema/connector.schema.json"),
            "demo", SPEC.resolve("driver-sdk/example-driver/src/driver/schema/connector.schema.json"));

    static ConnectorSchema schema(String name) throws Exception {
        return ConnectorSchema.parse(Files.readString(SCHEMAS.get(name)));
    }

    /** 수집 드라이버 스키마 검사 대상: 장치에서 command를 뺀 것. */
    static List<String> check(String deviceYaml) throws Exception {
        List<String> e = new ArrayList<>(ConnectorFiles.structure(deviceYaml));
        JsonNode d = Yaml.MAPPER.readTree(deviceYaml);
        ObjectNode dev = ((ObjectNode) d).deepCopy();
        dev.remove("command");
        e.addAll(schema(dev.path("connector").asText()).validate(dev, "devices[" + dev.path("deviceId").asText() + "]"));
        return e;
    }

    @Test
    void officialSchemasFollowProfileV1() throws Exception {
        for (Map.Entry<String, Path> s : SCHEMAS.entrySet())
            assertEquals(List.of(), ConnectorSchema.profileErrors(Files.readString(s.getValue())), s.getKey());
    }

    @Test
    void connectorFilesAndTckExamplesAreV2AndPassPackSchemas() throws Exception {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> w = Files.walk(SPEC.resolve("dev"))) {
            w.filter(p -> p.toString().endsWith(".yaml") && p.getParent().getFileName().toString().equals("connectors")).forEach(files::add);
        }
        for (String m : List.of("drivers/opcua", "drivers/modbus", "drivers/lora", "driver-sdk/example-driver"))
            files.add(SPEC.resolve(m + "/src/tck/device.yaml"));
        assertTrue(files.size() >= 8, files.toString());
        for (Path f : files) assertEquals(List.of(), check(Files.readString(f)), f.toString());
    }

    @Test
    void hardcodedRulesNowLiveInPackSchemas() throws Exception {
        String opcua = Files.readString(SPEC.resolve("dev/render/connectors/PLC-03.yaml"));
        assertTrue(check(opcua.replace("opc.tcp://plc-sim:4842", "http://plc-sim:4842")).stream().anyMatch(x -> x.contains(".endpoint")));
        assertTrue(check(opcua.replace(", addr: 'ns=3;s=\"DB10\".\"Run\".\"State\"'", "")).stream()
                .anyMatch(x -> x.contains("tags[run/state]") && x.contains("addr")));
        assertTrue(check(opcua.replace("security: none", "security: basic256")).stream().anyMatch(x -> x.contains("params.security")));
        String modbus = Files.readString(SPEC.resolve("dev/render-fakeplc/connectors/PLC-03.yaml"));
        assertTrue(check(modbus.replace("addr: \"100\"", "addr: \"40x\"")).stream().anyMatch(x -> x.contains("tags[weld/current].addr")));
        assertFalse(check(modbus.replace("endpoint: tcp://fake-plc:504\n", "")).isEmpty(), "endpoint 또는 params.host 필수");
        assertEquals(List.of(), check(modbus.replace("endpoint: tcp://fake-plc:504\n", "").replace("params: { unitId: 1 }", "params: { host: fake-plc, port: 504, unitId: 1 }")));
        String lora = Files.readString(SPEC.resolve("dev/render-fakeplc/connectors/A84041000181C061.yaml"));
        assertTrue(check(lora.replace("  topicFilter: application/+/device/+/event/up\n", "")).stream().anyMatch(x -> x.contains("params.topicFilter")));
        // 옛 필드는 구조 검사에서
        assertTrue(check(lora.replace("addr: temperature", "field: temperature")).stream().anyMatch(x -> x.contains("field field is not allowed in iiot/v2")));
        // 드라이버 고유 값을 params 밖에 두면 스키마가 거부 (additionalProperties: false)
        assertFalse(EdgeConfigValidator.structure("devices:\n  - { deviceId: X-1, connector: opcua, security: none }\n").isEmpty());
    }

    @Test
    void localBusAclHasNoWriteProxyTopics() throws Exception {
        String acl = Files.readString(SPEC.resolve("localbus/acl"));
        String rules = String.join("\n", acl.lines().filter(l -> !l.startsWith("#")).toList());
        assertFalse(rules.contains("cmd/write") || rules.contains("cmd/result") || rules.contains("cmd/alive"), rules);
        assertTrue(rules.contains("user c04\ntopic read local/v1/cmd/req\ntopic write local/v1/cmd/ack\ntopic read local/v1/raw/+"), rules);
        String render = Files.readString(SPEC.resolve("localbus/localbus-render"));
        assertTrue(render.contains("(raw|birth|conn)") && !render.contains("cmd\\/result") && !render.contains("cmd/alive"),
                "드라이버 ACL은 raw·birth·conn 쓰기 줄만 받는다");
        String entry = Files.readString(SPEC.resolve("localbus/entrypoint.sh"));
        assertTrue(entry.contains("trap reload HUP") && entry.contains("kill -HUP \"$MOSQ\""), "SIGHUP 재적재 (B16-7)");
    }
}
