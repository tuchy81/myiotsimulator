package com.myiot.kafkaconsole.config;

import com.myiot.kafkaarea.catalog.AclCatalog;
import com.myiot.kafkaarea.catalog.KafkaAreaConfig;
import com.myiot.kafkaarea.catalog.TopicCatalog;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** kafka-area.yaml 과 카탈로그 파일을 읽어 들고 있는다. 파일이 원본이다 (스펙 05 §4). */
@Component
public class CatalogHolder {
    private static final Logger log = LoggerFactory.getLogger(CatalogHolder.class);
    /** 설치 파일이 없을 때(단위 실행)의 기본값: 단일 노드 개발 구성. */
    private static final String DEFAULT_AREA = """
            apiVersion: iiot/v1
            kind: KafkaAreaConfig
            division: D01
            bootstrap: kafka-d01.hhi.local:9093
            cluster:
              controllers: 1
              brokers: 1
              defaults: { replicationFactor: 1, minInsyncReplicas: 1 }
            auth: { mode: mtls }
            contractVer: "1.0"
            """;

    private final ConsoleProperties props;
    private volatile KafkaAreaConfig area;
    private volatile TopicCatalog topics;
    private volatile AclCatalog acls;
    private volatile AclCatalog productionAcls;
    private volatile String source;
    private volatile long loadedAt;

    public CatalogHolder(ConsoleProperties props) {
        this.props = props;
    }

    @PostConstruct
    public synchronized void reload() throws IOException {
        Path areaFile = Path.of(props.areaFile());
        if (Files.isRegularFile(areaFile)) {
            area = KafkaAreaConfig.load(areaFile);
        } else {
            log.warn("{} 이 없어 기본 설정(단일 노드)을 씁니다", areaFile);
            area = KafkaAreaConfig.parse(DEFAULT_AREA);
        }
        Path dir = Path.of(props.catalogDir());
        boolean fromDir = Files.isRegularFile(dir.resolve("topics.yaml"));
        source = fromDir ? dir.toString() : "classpath:/catalog";
        topics = TopicCatalog.parse(read(dir, fromDir, "topics.yaml"));
        AclCatalog base = AclCatalog.parse(read(dir, fromDir, "acls.yaml"));
        productionAcls = base;
        AclCatalog merged = base;
        for (String o : props.overlayList()) merged = merged.merge(AclCatalog.parse(read(dir, fromDir, o)));
        acls = merged;
        loadedAt = System.currentTimeMillis();
        log.info("카탈로그를 읽었습니다: {} (덧씌움 {}), 사업부 {}, RF {}, minISR {}", source, props.overlayList(),
                area.division(), area.rf(), area.cluster().defaults().minInsyncReplicas());
    }

    private static String read(Path dir, boolean fromDir, String name) throws IOException {
        if (fromDir) return Files.readString(dir.resolve(name));
        try (InputStream in = CatalogHolder.class.getResourceAsStream("/catalog/" + name)) {
            if (in == null) throw new IOException("catalog file not found: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    public KafkaAreaConfig area() { return area; }

    public TopicCatalog topics() { return topics; }

    /** 덧씌움까지 합친 ACL 카탈로그 (적용 대상). */
    public AclCatalog acls() { return acls; }

    /** 덧씌움을 뺀 운영 카탈로그. */
    public AclCatalog productionAcls() { return productionAcls; }

    public List<String> overlays() { return props.overlayList(); }

    public String source() { return source; }

    public long loadedAt() { return loadedAt; }

    /** 콘솔 자신이 붙는 부트스트랩 주소. */
    public String bootstrap() {
        return props.bootstrap() == null || props.bootstrap().isBlank() ? area.bootstrap() : props.bootstrap();
    }
}
