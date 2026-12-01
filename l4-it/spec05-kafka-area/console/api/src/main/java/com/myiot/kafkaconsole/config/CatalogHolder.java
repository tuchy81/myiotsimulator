package com.myiot.kafkaconsole.config;

import com.myiot.kafkaarea.catalog.AclCatalog;
import com.myiot.kafkaarea.catalog.KafkaAreaConfig;
import com.myiot.kafkaarea.catalog.SiteList;
import com.myiot.kafkaarea.catalog.TopicCatalog;
import com.myiot.kafkaarea.catalog.TopicCatalogEditor;
import java.nio.file.StandardCopyOption;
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

/**
 * kafka-area.yaml 과 카탈로그 파일을 읽어 들고 있는다. 파일이 원본이다 (스펙 05 §4, §5.1).
 * 원본은 클러스터 기준 = kafka-area.yaml, 토픽 = catalog/topics.yaml (+ 펼칠 사이트 목록 catalog/sites.yaml), 계정·권한 = catalog/acls.yaml.
 * 콘솔이 고치는 파일은 topics.yaml 의 파티션 수와 sites.yaml 뿐이고, 항상 파일을 먼저 고친 뒤 클러스터에 적용한다 (MUST).
 */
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

    public static final String SITES_FILE = "sites.yaml";

    private final ConsoleProperties props;
    private volatile KafkaAreaConfig area;
    private volatile TopicCatalog topics;
    private volatile AclCatalog acls;
    private volatile AclCatalog productionAcls;
    private volatile String source;
    private volatile long loadedAt;
    private volatile SiteList siteList = new SiteList(List.of());
    private volatile boolean fromDir;
    private volatile boolean sitesFilePresent;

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
        this.fromDir = fromDir;
        Path sitesFile = dir.resolve(SITES_FILE);
        sitesFilePresent = fromDir && Files.isRegularFile(sitesFile);
        if (sitesFilePresent) siteList = SiteList.parse(Files.readString(sitesFile));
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

    // ---------- 원본 고치기 (스펙 05 §5.1: 원본을 먼저 고치고 그다음 클러스터에 적용한다) ----------

    /** 사이트 목록 (sites.yaml). */
    public SiteList siteList() { return siteList; }

    /** sites.yaml 이 있는지. 없으면 v1.0 설치에서 올라온 것이므로 DB 의 목록으로 처음 한 번 만든다. */
    public boolean sitesFilePresent() { return sitesFilePresent; }

    /** 카탈로그를 디렉터리에서 읽었는지 (아니면 jar 안의 기본 카탈로그 = 고칠 수 없음, 사이트 목록은 메모리에만). */
    public boolean fromDir() { return fromDir; }

    /** 원본 디렉터리에 쓸 수 있는지 (설치 점검 표시용). */
    public boolean sourceWritable() {
        return fromDir && Files.isWritable(Path.of(props.catalogDir()));
    }

    public String areaFile() { return props.areaFile(); }

    public synchronized void saveSites(SiteList next) {
        if (fromDir) {
            write(Path.of(props.catalogDir()).resolve(SITES_FILE), next.toYaml());
            sitesFilePresent = true;
        }
        siteList = next;
    }

    /** topics.yaml 의 한 항목의 파티션 수를 늘린다. 변경 전 값을 돌려준다. */
    public synchronized int setTopicPartitions(String entryName, int partitions) {
        if (!fromDir) throw sourceReadOnly("jar 안의 기본 카탈로그는 고칠 수 없습니다");
        Path file = Path.of(props.catalogDir()).resolve("topics.yaml");
        try {
            String before = Files.readString(file);
            int old = TopicCatalogEditor.partitionsOf(TopicCatalog.parse(before), entryName);
            String after = TopicCatalogEditor.setPartitions(before, entryName, partitions);
            write(file, after);
            topics = TopicCatalog.parse(after);
            return old;
        } catch (IOException e) {
            throw sourceReadOnly(e.toString());
        }
    }

    private static void write(Path file, String content) {
        try {
            Path tmp = file.resolveSibling("." + file.getFileName() + ".tmp");
            Files.writeString(tmp, content);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw sourceReadOnly(file + ": " + e);
        }
    }

    private static com.myiot.kafkaconsole.common.ApiException sourceReadOnly(String why) {
        return com.myiot.kafkaconsole.common.ApiException.conflict("SOURCE_READONLY",
                "원본 파일을 고칠 수 없어 클러스터에도 적용하지 않았습니다 (원본을 먼저 고친다. 스펙 05 §5.1): " + why);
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
