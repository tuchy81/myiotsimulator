package com.myiot.kafkaconsole.drift;

import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaconsole.config.ConsoleProperties;
import com.myiot.kafkaconsole.config.KafkaClients;
import com.myiot.kafkaconsole.monitor.AdminUseDetector;
import com.myiot.kafkaconsole.monitor.CertService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.config.ConfigResource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** K1 의 v1.1 부분: 클러스터 기준 어긋남과 되돌리기, 버전·인증서 만료일, 관리자 계정 사용 (admin). */
@RestController
public class ClusterController {
    private final DriftService drift;
    private final CertService certs;
    private final KafkaClients clients;
    private final ConsoleProperties props;
    private final AdminUseDetector adminUse;

    public ClusterController(DriftService drift, CertService certs, KafkaClients clients, ConsoleProperties props, AdminUseDetector adminUse) {
        this.drift = drift;
        this.certs = certs;
        this.clients = clients;
        this.props = props;
        this.adminUse = adminUse;
    }

    public record RevertRequest(List<String> keys, String reason) {}

    /** 클러스터 기준(kafka-area.yaml)과 실제의 차이. */
    @GetMapping("/api/cluster/diff")
    public Map<String, Object> diff() throws Exception {
        return drift.clusterDiffView();
    }

    /** 차이를 원본으로 되돌리기. keys 를 비우면 전부. */
    @PostMapping("/api/cluster/diff/revert")
    public Map<String, Object> revert(@RequestBody(required = false) RevertRequest body) throws Exception {
        return drift.revertCluster(body == null ? null : body.keys(), body == null ? null : body.reason());
    }

    /** Kafka·스키마 레지스트리 버전, 인증서 만료일. */
    @GetMapping("/api/cluster/info")
    public Map<String, Object> info(@RequestParam(defaultValue = "false") boolean fresh) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kafka", kafkaVersion());
        out.put("schemaRegistry", schemaRegistry());
        out.put("certificates", certs.list(fresh));
        out.put("certWarnDays", props.certWarnDays());
        return out;
    }

    /** 관리자 계정 사용: 콘솔 밖 사용(감지)과 콘솔이 관리자 인증서를 연 기록 (스펙 05 §5.2). */
    @GetMapping("/api/cluster/admin-use")
    public Map<String, Object> adminUse() {
        return adminUse.view();
    }

    /**
     * Kafka 프로토콜은 브로커의 배포판 버전을 알려 주지 않는다. 브로커 설정의 inter.broker.protocol.version 기본값(= 그 브로커 버전의
     * 최신 메타데이터 버전, 예 3.9-IV0)과 확정된 metadata.version, 설치할 때 쓴 이미지 이름을 보여 준다.
     */
    private Map<String, Object> kafkaVersion() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("image", props.kafkaImage() == null || props.kafkaImage().isBlank() ? null : props.kafkaImage());
        try {
            var admin = clients.admin();
            Node first = admin.describeCluster().nodes().get(10, TimeUnit.SECONDS).iterator().next();
            ConfigResource res = new ConfigResource(ConfigResource.Type.BROKER, String.valueOf(first.id()));
            Config cfg = admin.describeConfigs(List.of(res)).all().get(10, TimeUnit.SECONDS).get(res);
            String ibp = cfg.get("inter.broker.protocol.version") == null ? null : cfg.get("inter.broker.protocol.version").value();
            m.put("interBrokerProtocolVersion", ibp);
            m.put("version", ibp == null ? null : ibp.replaceAll("-IV\\d+$", ""));
            try {
                var f = admin.describeFeatures().featureMetadata().get(10, TimeUnit.SECONDS).finalizedFeatures().get("metadata.version");
                m.put("metadataVersionLevel", f == null ? null : f.maxVersionLevel());
            } catch (Exception e) {
                m.put("metadataVersionLevel", null);
            }
        } catch (Exception e) {
            m.put("error", ClusterInspector.rootMessage(e));
        }
        return m;
    }

    private Map<String, Object> schemaRegistry() {
        Map<String, Object> m = new LinkedHashMap<>();
        String url = props.schemaRegistryUrl();
        m.put("configured", url != null && !url.isBlank());
        m.put("url", url == null || url.isBlank() ? null : url);
        if (url == null || url.isBlank()) {
            m.put("version", null);
            m.put("note", "스키마 레지스트리는 선택 구성요소이고 이 설치에는 없습니다 (kafka-area.yaml dev.schemaRegistry)");
            return m;
        }
        try {
            HttpResponse<String> r = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build().send(
                    HttpRequest.newBuilder(URI.create(url.replaceAll("/+$", "") + "/apis/registry/v2/system/info")).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            var json = com.myiot.contracts.Json.MAPPER.readTree(r.body());
            m.put("name", json.path("name").asText(null));
            m.put("version", json.path("version").asText(null));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            m.put("version", null);
            m.put("error", e.toString());
        }
        return m;
    }
}
