package com.myiot.kafkaconsole.schema;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.Json;
import com.myiot.contracts.payload.CmdAck;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.payload.ConnectionPackage;
import com.myiot.contracts.payload.Health;
import com.myiot.contracts.payload.Lifecycle;
import com.myiot.contracts.payload.StdRecord;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.CatalogHolder;
import com.myiot.kafkaconsole.config.ConsoleProperties;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * K9 스키마. 개발 환경에서는 스키마 레지스트리(Apicurio)가 선택 사항이다.
 * - 묶음 스키마: 계약 라이브러리의 페이로드 구조(자동 추출), Protobuf 디스크립터(Sparkplug B, StdRecord), schemas 디렉터리의 스키마 파일
 *   (시험 벡터·설명 문서 제외).
 * - 레지스트리가 설정돼 있으면(IIOT_SCHEMA_REGISTRY_URL) 연결 상태를 보여주고, '동기화 재시도'로 묶음 스키마를 올린다.
 */
@RestController
public class SchemaController {
    /** 계약 라이브러리에서 구조를 뽑아 보여줄 페이로드: 이름 → {클래스, 쓰이는 토픽}. */
    private static final Map<String, Object[]> TYPES = new LinkedHashMap<>();

    static {
        TYPES.put("Lifecycle", new Object[] {Lifecycle.class, "iiot.device.lifecycle"});
        TYPES.put("Health", new Object[] {Health.class, "iiot.device.health"});
        TYPES.put("StdRecord (JSON)", new Object[] {StdRecord.class, "iiot.std.{site} — 1차 JSON (허브 stub C09). 허브 C09 는 Protobuf StdRecord 를 쓴다"});
        TYPES.put("CommandClaims", new Object[] {CommandClaims.class, "iiot.cmd.request.{site} (JWS 페이로드)"});
        TYPES.put("CmdAck", new Object[] {CmdAck.class, "iiot.cmd.result"});
        TYPES.put("ConnectionPackage", new Object[] {ConnectionPackage.class, "접속 패키지 (스펙 00 §6.5)"});
    }

    private final ConsoleProperties props;
    private final CatalogHolder catalog;
    private final AuditLog audit;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private volatile Map<String, Object> lastSync;

    public SchemaController(ConsoleProperties props, CatalogHolder catalog, AuditLog audit) {
        this.props = props;
        this.catalog = catalog;
        this.audit = audit;
    }

    @GetMapping("/api/schemas")
    public Map<String, Object> schemas() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contractVer", ContractVersion.CURRENT);
        out.put("schemas", bundled());
        out.put("registry", registry());
        out.put("lastSync", lastSync);
        return out;
    }

    /** 동기화 재시도 (operator 이상). */
    @PostMapping("/api/schemas/sync")
    public Map<String, Object> sync() {
        String url = props.schemaRegistryUrl();
        if (url == null || url.isBlank()) {
            throw ApiException.conflict("REGISTRY_NOT_CONFIGURED", "스키마 레지스트리가 설정되지 않았습니다 (선택 구성요소). "
                    + "compose 의 schema 프로필을 켜고 IIOT_SCHEMA_REGISTRY_URL 을 지정하세요");
        }
        List<Map<String, Object>> results = new ArrayList<>();
        int ok = 0;
        for (Map<String, Object> s : bundled()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("name", s.get("name"));
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(strip(url) + "/apis/registry/v2/groups/iiot-contract-"
                                + ContractVersion.CURRENT + "/artifacts?ifExists=RETURN_OR_UPDATE"))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json")
                        .header("X-Registry-ArtifactId", String.valueOf(s.get("name")))
                        .header("X-Registry-ArtifactType", "JSON")
                        .POST(HttpRequest.BodyPublishers.ofString(String.valueOf(s.get("content")))).build();
                HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
                r.put("status", res.statusCode() / 100 == 2 ? "SYNCED" : "FAILED");
                r.put("http", res.statusCode());
                if (res.statusCode() / 100 == 2) ok++;
            } catch (Exception e) {
                r.put("status", "FAILED");
                r.put("error", e.toString());
            }
            results.add(r);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ts", System.currentTimeMillis());
        out.put("synced", ok);
        out.put("total", results.size());
        out.put("results", results);
        lastSync = out;
        if (ok == results.size()) audit.ok("SCHEMA_SYNC", url, Map.of("synced", ok));
        else audit.failed("SCHEMA_SYNC", url, out);
        return out;
    }

    private Map<String, Object> registry() {
        Map<String, Object> m = new LinkedHashMap<>();
        String url = props.schemaRegistryUrl();
        var sr = catalog.area().schemaRegistry();
        m.put("upstream", sr == null ? null : sr.upstream());
        m.put("upstreamState", "개발 환경에서는 그룹 원본에 연결하지 않습니다 (운영에서 Apicurio 복제로 대체)");
        m.put("configured", url != null && !url.isBlank());
        m.put("url", url);
        if (url == null || url.isBlank()) {
            m.put("reachable", false);
            m.put("state", "미설정 (선택 구성요소)");
            return m;
        }
        try {
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(strip(url) + "/apis/registry/v2/search/artifacts?limit=100"))
                    .timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            boolean ok = res.statusCode() == 200;
            m.put("reachable", ok);
            m.put("state", ok ? "연결됨" : "HTTP " + res.statusCode());
            if (ok) m.put("artifactCount", Json.MAPPER.readTree(res.body()).path("count").asInt());
        } catch (Exception e) {
            m.put("reachable", false);
            m.put("state", "연결 실패: " + e);
        }
        return m;
    }

    private static String strip(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private List<Map<String, Object>> bundled() {
        List<Map<String, Object>> out = new ArrayList<>();
        TYPES.forEach((name, v) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("contractVer", ContractVersion.CURRENT);
            m.put("source", "계약 라이브러리 (com.myiot:iiot-contract)");
            m.put("usedBy", v[1]);
            m.put("format", "json");
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("title", name);
            schema.putAll(describe((Class<?>) v[0], 0));
            m.put("content", Json.writeString(schema));
            out.add(m);
        });
        Map<String, Object> sp = new LinkedHashMap<>();
        sp.put("name", "SparkplugB Payload");
        sp.put("contractVer", ContractVersion.CURRENT);
        sp.put("source", "계약 라이브러리 (sparkplug_b.proto, org.eclipse.tahu.protobuf)");
        sp.put("usedBy", "iiot.raw.{site}, iiot.device.birth.{site}");
        sp.put("format", "protobuf");
        sp.put("content", org.eclipse.tahu.protobuf.SparkplugBProto.getDescriptor().toProto().toString());
        out.add(sp);
        Map<String, Object> std = new LinkedHashMap<>();
        std.put("name", "StdRecord (Protobuf)");
        std.put("contractVer", ContractVersion.CURRENT);
        std.put("source", "계약 라이브러리 (std_record.proto, hd.iiot.std.v1.StdRecord)");
        std.put("usedBy", "iiot.std.{site} (헤더 contentType=application/x-protobuf;type=hd.iiot.std.v1.StdRecord)");
        std.put("format", "protobuf");
        std.put("content", com.myiot.contracts.std.StdRecord.getDescriptor().getFile().toProto().toString());
        out.add(std);
        Path dir = Path.of(props.schemaDir());
        if (Files.isDirectory(dir)) {
            try (Stream<Path> files = Files.walk(dir, 3)) {
                files.filter(Files::isRegularFile).filter(f -> isSchemaFile(dir, f)).sorted().limit(200).forEach(f -> {
                    try {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("name", dir.relativize(f).toString());
                        m.put("contractVer", ContractVersion.CURRENT);
                        m.put("source", "shared/spec00-contract/schemas");
                        m.put("usedBy", null);
                        String n = f.getFileName().toString();
                        m.put("format", n.contains(".") ? n.substring(n.lastIndexOf('.') + 1) : "text");
                        m.put("content", Files.size(f) > 512 * 1024 ? "(512KB 초과, 생략)" : Files.readString(f));
                        out.add(m);
                    } catch (Exception ignored) {
                        // 읽지 못한 파일은 건너뛴다
                    }
                });
            } catch (Exception ignored) {
                // 디렉터리를 읽지 못하면 계약 라이브러리 것만 보여준다
            }
        }
        return out;
    }

    /**
     * schemas 디렉터리에서 스키마로 보여줄 파일인가. 스키마 정의(*.schema.json, *.proto, *.avsc)만 보여 준다.
     * 시험 벡터(test-vectors/ 아래의 예제 JSON)와 설명 문서(*.md)는 스키마가 아니다.
     */
    public static boolean isSchemaFile(Path dir, Path f) {
        Path rel = dir.relativize(f);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            if (rel.getName(i).toString().equals("test-vectors")) return false;
        }
        String n = f.getFileName().toString().toLowerCase();
        return n.endsWith(".schema.json") || n.endsWith(".proto") || n.endsWith(".avsc");
    }

    /** 레코드 구조를 JSON Schema 비슷한 형태로. */
    private static Map<String, Object> describe(Type t, int depth) {
        Map<String, Object> m = new LinkedHashMap<>();
        Class<?> c = t instanceof Class<?> x ? x : t instanceof ParameterizedType p ? (Class<?>) p.getRawType() : Object.class;
        if (c.isRecord() && depth < 5) {
            m.put("type", "object");
            Map<String, Object> props = new LinkedHashMap<>();
            for (RecordComponent rc : c.getRecordComponents()) {
                var jp = rc.getAccessor().getAnnotation(com.fasterxml.jackson.annotation.JsonProperty.class);
                if (jp == null) {
                    try {
                        jp = c.getDeclaredField(rc.getName()).getAnnotation(com.fasterxml.jackson.annotation.JsonProperty.class);
                    } catch (NoSuchFieldException ignored) {
                        // 없음
                    }
                }
                props.put(jp != null && !jp.value().isEmpty() ? jp.value() : rc.getName(), describe(rc.getGenericType(), depth + 1));
            }
            m.put("properties", props);
        } else if (c.isEnum()) {
            m.put("type", "string");
            m.put("enum", Stream.of(c.getEnumConstants()).map(String::valueOf).toList());
        } else if (Collection.class.isAssignableFrom(c)) {
            m.put("type", "array");
            if (t instanceof ParameterizedType p) m.put("items", describe(p.getActualTypeArguments()[0], depth + 1));
        } else if (Map.class.isAssignableFrom(c)) {
            m.put("type", "object");
            m.put("additionalProperties", true);
        } else if (c == String.class) {
            m.put("type", "string");
        } else if (c == boolean.class || c == Boolean.class) {
            m.put("type", "boolean");
        } else if (c == int.class || c == Integer.class || c == long.class || c == Long.class) {
            m.put("type", "integer");
        } else if (Number.class.isAssignableFrom(c) || c == double.class || c == float.class) {
            m.put("type", "number");
        } else {
            m.put("type", "any");
        }
        return m;
    }
}
