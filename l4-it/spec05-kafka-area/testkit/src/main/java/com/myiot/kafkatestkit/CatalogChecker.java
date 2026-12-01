package com.myiot.kafkatestkit;

import com.myiot.kafkaarea.catalog.AclCatalog;
import com.myiot.kafkaarea.catalog.AclDiff;
import com.myiot.kafkaarea.catalog.AclRule;
import com.myiot.kafkaarea.catalog.ActualTopic;
import com.myiot.kafkaarea.catalog.CatalogDiff;
import com.myiot.kafkaarea.catalog.CatalogRules;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaarea.catalog.KafkaAreaConfig;
import com.myiot.kafkaarea.catalog.KafkaTls;
import com.myiot.kafkaarea.catalog.TopicCatalog;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.kafka.clients.admin.Admin;

/** 카탈로그 검사기 (스펙 05 §7). CI 에서 쓴다: 차이가 없으면 0, 있으면 1, 실행 오류는 2. */
final class CatalogChecker {
    private CatalogChecker() {}

    static int run(Args a) throws Exception {
        String bootstrap = a.get("bootstrap", "KAFKA_BOOTSTRAP", "kafka-d01.hhi.local:9093");
        // 읽기만 하므로 읽기 전용 계정(kafka-console)으로 붙는다. 관리자 인증서는 비상용이다 (스펙 05 §5.2)
        String cert = a.get("cert", "KAFKA_CERT", "/pki/kafka-clients/kafka-console/client.crt");
        String key = a.get("key", "KAFKA_KEY", "/pki/kafka-clients/kafka-console/client.key");
        String ca = a.get("ca", "KAFKA_CA", "/pki/ca.crt");
        Path dir = Path.of(a.get("catalog-dir", "IIOT_CATALOG_DIR", "/etc/iiot-kafka/catalog"));
        List<String> overlays = a.list("overlay", null);
        String areaFile = a.get("area", "IIOT_AREA_FILE", null);
        String rfOpt = a.get("rf", null);
        List<String> sitesOpt = a.list("sites", null);
        List<String> stopped = new ArrayList<>(a.list("stopped-sites", null));
        boolean production = a.flag("production"), offline = a.flag("offline"), noAcls = a.flag("no-acls");
        a.rejectUnknown();

        TopicCatalog topics = TopicCatalog.load(dir.resolve("topics.yaml"));
        // v1.1: 사이트 목록의 원본은 catalog/sites.yaml 이다. 있으면 --sites 를 주지 않았을 때 그것을 쓴다
        com.myiot.kafkaarea.catalog.SiteList siteList = java.nio.file.Files.isRegularFile(dir.resolve("sites.yaml"))
                ? com.myiot.kafkaarea.catalog.SiteList.parse(java.nio.file.Files.readString(dir.resolve("sites.yaml"))) : null;
        AclCatalog acls = AclCatalog.load(dir.resolve("acls.yaml"));
        for (String o : overlays) acls = acls.merge(AclCatalog.load(dir.resolve(o)));
        short rf = rfOpt != null ? Short.parseShort(rfOpt) : areaFile != null ? KafkaAreaConfig.load(Path.of(areaFile)).rf() : 3;

        int problems = 0;
        System.out.println("catalog-check: 카탈로그 " + dir + " (계약 " + topics.contractVer() + ", 덧씌움 " + overlays + ", RF " + rf + ")");

        String bridge = CatalogRules.bridgeMismatch(acls);
        if (bridge != null) {
            System.out.println("  [RULE] " + bridge);
            problems++;
        }
        if (production) {
            List<String> v = CatalogRules.productionViolations(acls);
            for (String s : v) System.out.println("  [RULE] " + s);
            problems += v.size();
            System.out.println("운영 규칙(카탈로그 파일): " + (v.isEmpty() ? "통과 — dev-test 없음, iiot.cmd.request.* 쓰기는 c10-command 만, kafka-console 은 읽기 전용, kafka-console-maint 는 birth 쓰기·dlq/unmapped 삭제만" : "위반 " + v.size() + "건"));
        }
        if (offline) return verdict(problems);

        Map<String, Object> props = KafkaTls.clientProps(bootstrap, cert, key, ca);
        props.put("client.id", "catalog-checker");
        props.put("request.timeout.ms", 10_000);
        props.put("default.api.timeout.ms", 20_000);
        try (Admin admin = Admin.create(props)) {
            ClusterInspector insp = new ClusterInspector(admin);
            List<ActualTopic> actual = insp.actualTopics();
            Set<String> sites = new TreeSet<>(sitesOpt);
            if (sitesOpt.isEmpty() && siteList != null) {
                sites.addAll(siteList.codes());
                if (stopped.isEmpty()) for (String c : siteList.codes()) if (!siteList.activeCodes().contains(c)) stopped.add(c);
                System.out.println("사이트(sites.yaml): " + sites + (stopped.isEmpty() ? "" : ", 중지 " + stopped));
            } else if (sitesOpt.isEmpty()) {
                for (ActualTopic t : actual) if (t.name().startsWith("iiot.raw.")) sites.add(t.name().substring("iiot.raw.".length()));
                System.out.println("사이트(토픽에서 추정): " + sites);
            } else {
                System.out.println("사이트: " + sites);
            }
            List<CatalogDiff.Drift> td = CatalogDiff.topics(topics.expand(sites, rf), actual);
            for (CatalogDiff.Drift d : td) {
                System.out.printf("  [TOPIC] %-18s %s%s%n", d.kind(), d.topic(),
                        d.key() == null ? (d.kind() == CatalogDiff.Kind.EXTRA ? "  (카탈로그 밖: " + d.actual() + ")" : "  (기대: " + d.expected() + ")")
                                : "  " + d.key() + ": 기대 " + d.expected() + ", 실제 " + d.actual());
            }
            System.out.println("토픽 차이: " + td.size() + "건 (실제 " + actual.stream().filter(t -> !t.name().startsWith("__")).count() + "개)");
            problems += td.size();
            if (!noAcls) {
                List<String> active = new ArrayList<>(sites);
                active.removeAll(stopped);
                Set<AclRule> actualAcls = insp.actualAcls();
                List<AclDiff.Drift> ad = AclDiff.diff(acls.render(active), actualAcls);
                for (AclDiff.Drift d : ad) {
                    AclRule r = d.rule();
                    System.out.printf("  [ACL]   %-18s User:%s %s %s %s:%s%n", d.category() == null ? d.kind() : d.kind() + "/" + d.category(), r.principal(), r.permission(), r.operation(),
                            r.resourceType(), ("PREFIXED".equals(r.patternType()) ? r.resourceName() + "*" : r.resourceName()));
                }
                System.out.println("ACL 차이: " + ad.size() + "건 (실제 " + actualAcls.size() + "건)");
                problems += ad.size();
                if (production) {
                    List<String> v = CatalogRules.productionViolations(actualAcls);
                    for (String s : v) System.out.println("  [RULE] (클러스터) " + s);
                    problems += v.size();
                    System.out.println("운영 규칙(클러스터 ACL): " + (v.isEmpty() ? "통과" : "위반 " + v.size() + "건"));
                }
            }
        } catch (Exception e) {
            System.err.println("catalog-check: 클러스터 조회 실패: " + ClusterInspector.rootMessage(e));
            return 2;
        }
        return verdict(problems);
    }

    private static int verdict(int problems) {
        System.out.println(problems == 0 ? "결과: 차이 없음 (OK)" : "결과: 문제 " + problems + "건 (DRIFT)");
        return problems == 0 ? 0 : 1;
    }
}
