package com.myiot.kafkaconsole.install;

import com.myiot.contracts.ContractVersion;
import com.myiot.kafkaarea.catalog.CatalogRules;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaarea.catalog.KafkaAreaConfig;
import com.myiot.kafkaconsole.catalog.CatalogService;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.CatalogHolder;
import com.myiot.kafkaconsole.config.KafkaClients;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.CreateTopicsOptions;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.config.ConfigResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** K1 설치 점검과 초기 설정 마법사 (스펙 05 §3.3 클러스터 기준, S5-01). */
@Service
public class InstallService {
    private static final int TIMEOUT_S = 10;
    private final KafkaClients clients;
    private final CatalogHolder catalog;
    private final CatalogService catalogService;
    private final JdbcTemplate jdbc;
    private final AuditLog audit;

    public InstallService(KafkaClients clients, CatalogHolder catalog, CatalogService catalogService, JdbcTemplate jdbc, AuditLog audit) {
        this.clients = clients;
        this.catalog = catalog;
        this.catalogService = catalogService;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    private static Map<String, Object> item(String group, String id, String title, String level, boolean ok, Object expected, Object actual, String hint) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("group", group);
        m.put("id", id);
        m.put("title", title);
        m.put("level", level);     // MUST | SHOULD | INFO
        m.put("ok", ok);
        m.put("expected", expected == null ? null : String.valueOf(expected));
        m.put("actual", actual == null ? null : String.valueOf(actual));
        m.put("hint", hint);
        return m;
    }

    /**
     * 설치 점검. 평소 계정(kafka-console, 읽기 전용)으로 본다. 카탈로그의 ACL 을 적용하기 전에는 그 계정에 권한이 없으므로,
     * 그때만 관리자 인증서를 잠깐 열어 점검한다 (연 사실은 감사 기록에 남는다. 스펙 05 §5.2).
     */
    public Map<String, Object> check() {
        try {
            // 클러스터 DESCRIBE 가 있어야 되는 조회로 본다 (브로커 목록은 권한이 없어도 보인다)
            clients.admin().describeAcls(org.apache.kafka.common.acl.AclBindingFilter.ANY).values().get(TIMEOUT_S, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (KafkaClients.isUnauthorized(e)) {
                try {
                    return clients.withSuperuser("INSTALL_CHECK", "cluster", "초기 설치: kafka-console 계정의 권한을 적용하기 전",
                            su -> check(su, true));
                } catch (Exception ex) {
                    // 관리자 접속도 실패하면 아래에서 연결 실패로 표시한다
                }
            }
        }
        return check(clients.admin(), false);
    }

    private Map<String, Object> check(Admin admin, boolean bootstrap) {
        KafkaAreaConfig area = catalog.area();
        List<Map<String, Object>> items = new ArrayList<>();
        ClusterInspector insp = new ClusterInspector(admin);
        String who = bootstrap ? "관리자 인증서 — kafka-console 권한 적용 전" : "kafka-console 인증서";
        boolean connected = false;

        // 1. 연결
        Collection<Node> nodes = List.of();
        try {
            var c = admin.describeCluster();
            nodes = c.nodes().get(TIMEOUT_S, TimeUnit.SECONDS);
            String id = c.clusterId().get(TIMEOUT_S, TimeUnit.SECONDS);
            connected = true;
            items.add(item("연결", "connect", "클러스터 연결 (mTLS, " + who + ")", "MUST", true, catalog.bootstrap(), "clusterId " + id, null));
        } catch (Exception e) {
            items.add(item("연결", "connect", "클러스터 연결 (mTLS, " + who + ")", "MUST", false, catalog.bootstrap(),
                    ClusterInspector.rootMessage(e), "Kafka 가 떠 있는지, 부트스트랩 주소와 인증서 경로가 맞는지 확인하세요"));
        }
        try {
            jdbc.queryForObject("select count(*) from site", Long.class);
            items.add(item("연결", "db", "콘솔 DB (PostgreSQL, 스키마 적용)", "MUST", true, "연결됨", "연결됨", null));
        } catch (Exception e) {
            items.add(item("연결", "db", "콘솔 DB (PostgreSQL, 스키마 적용)", "MUST", false, "연결됨", e.getMessage(), null));
        }

        if (connected) {
            // 2. 브로커·컨트롤러 수
            items.add(item("클러스터", "brokers", "브로커 수", "MUST", nodes.size() == area.cluster().brokers(), area.cluster().brokers(), nodes.size(),
                    nodes.size() < area.cluster().brokers() ? "중단된 브로커가 있습니다" : null));
            try {
                int voters = admin.describeMetadataQuorum().quorumInfo().get(TIMEOUT_S, TimeUnit.SECONDS).voters().size();
                items.add(item("클러스터", "controllers", "컨트롤러(KRaft 투표자) 수", "MUST", voters == area.cluster().controllers(),
                        area.cluster().controllers(), voters, null));
            } catch (Exception e) {
                items.add(item("클러스터", "controllers", "컨트롤러(KRaft 투표자) 수", "SHOULD", false, area.cluster().controllers(),
                        ClusterInspector.rootMessage(e), null));
            }
            // 3. 브로커 설정 기준 (§3.3)
            try {
                Node first = nodes.iterator().next();
                ConfigResource res = new ConfigResource(ConfigResource.Type.BROKER, String.valueOf(first.id()));
                Config cfg = admin.describeConfigs(List.of(res)).all().get(TIMEOUT_S, TimeUnit.SECONDS).get(res);
                Map<String, String> b = new HashMap<>();
                for (ConfigEntry e : cfg.entries()) b.put(e.name(), e.value());
                int rf = area.cluster().defaults().replicationFactor(), isr = area.cluster().defaults().minInsyncReplicas();
                items.add(item("클러스터 기준", "rf", "기본 복제 계수 (default.replication.factor)", "MUST",
                        String.valueOf(rf).equals(b.get("default.replication.factor")), rf, b.get("default.replication.factor"),
                        rf < 3 ? "단일 노드 개발 구성입니다. 운영 기준은 RF=3" : null));
                items.add(item("클러스터 기준", "minIsr", "min.insync.replicas", "MUST",
                        String.valueOf(isr).equals(b.get("min.insync.replicas")), isr, b.get("min.insync.replicas"),
                        isr < 2 ? "단일 노드 개발 구성입니다. 운영 기준은 2" : null));
                items.add(item("클러스터 기준", "autoCreate", "토픽 자동 생성 끔 (auto.create.topics.enable)", "MUST",
                        "false".equals(b.get("auto.create.topics.enable")), "false", b.get("auto.create.topics.enable"), null));
                String authz = b.get("authorizer.class.name");
                items.add(item("클러스터 기준", "authorizer", "인가: StandardAuthorizer", "MUST",
                        authz != null && authz.endsWith("StandardAuthorizer"), "org.apache.kafka.metadata.authorizer.StandardAuthorizer", authz, null));
                // 리스너: 클라이언트 9093 은 TLS 만
                Map<String, String> proto = new HashMap<>();
                String map = b.get("listener.security.protocol.map");
                if (map != null) for (String kv : map.split(",")) {
                    String[] p = kv.trim().split(":");
                    if (p.length == 2) proto.put(p[0], p[1]);
                }
                String listeners = String.valueOf(b.get("listeners"));
                String clientListener = null;
                List<String> plain = new ArrayList<>();
                for (String l : listeners.split(",")) {
                    String name = l.trim().split("://")[0];
                    if (l.trim().endsWith(":9093")) clientListener = name;
                    if (!name.isEmpty() && "PLAINTEXT".equals(proto.getOrDefault(name, name))) plain.add(name);
                }
                String cp = clientListener == null ? null : proto.getOrDefault(clientListener, clientListener);
                items.add(item("클러스터 기준", "listenerTls", "클라이언트 리스너 9093 은 TLS", "MUST", "SSL".equals(cp) || "SASL_SSL".equals(cp),
                        "SSL", clientListener == null ? "9093 리스너 없음 (" + listeners + ")" : clientListener + " → " + cp, null));
                items.add(item("클러스터 기준", "clientAuth", "mTLS 필수 (ssl.client.auth=required)", "MUST",
                        "required".equals(b.get("ssl.client.auth")), "required", b.get("ssl.client.auth"), null));
                items.add(item("클러스터 기준", "plaintext", "평문 리스너 없음", "SHOULD", plain.isEmpty(), "없음",
                        plain.isEmpty() ? "없음" : String.join(",", plain),
                        plain.isEmpty() ? null : "개발용 PLAINTEXT 리스너가 켜져 있습니다. 운영에서는 끄세요 (kafka-area.yaml dev.plaintextListener)"));
            } catch (Exception e) {
                items.add(item("클러스터 기준", "brokerConfig", "브로커 설정 읽기", "MUST", false, null, ClusterInspector.rootMessage(e), null));
            }
            items.add(defaultDenyProbe());
            // 4. 카탈로그 적용 상태
            try {
                int n = catalogService.topicDiff(insp).size();
                items.add(item("카탈로그", "topics", "토픽 카탈로그 적용 (차이 0건)", "MUST", n == 0, "차이 0건", "차이 " + n + "건",
                        n == 0 ? null : "마법사의 '카탈로그 적용' 또는 토픽 카탈로그 화면에서 적용하세요"));
                int a = catalogService.aclDiff(insp).size();
                items.add(item("카탈로그", "acls", "계정·ACL 적용 (차이 0건)", "MUST", a == 0, "차이 0건", "차이 " + a + "건",
                        a == 0 ? null : "마법사의 '카탈로그 적용' 또는 계정·ACL 화면에서 적용하세요"));
            } catch (Exception e) {
                items.add(item("카탈로그", "topics", "카탈로그 비교", "MUST", false, null, ClusterInspector.rootMessage(e), null));
            }
        }
        // 4-1. 콘솔의 계정 (스펙 05 §5: 평소에는 읽기 전용 계정)
        items.add(item("카탈로그", "consolePrincipal", "콘솔의 평소 계정은 읽기 전용 (kafka-console)", bootstrap ? "INFO" : "MUST", !bootstrap,
                "kafka-console 로 조회", bootstrap ? "권한 미적용 — 카탈로그를 적용하세요" : "kafka-console 로 조회",
                bootstrap ? "카탈로그의 ACL 을 적용하면 콘솔의 조회가 kafka-console 계정으로 바뀝니다" : null));
        items.add(item("카탈로그", "sourceWritable", "원본(카탈로그 디렉터리)에 쓸 수 있음 (사이트 목록, 파티션 수)", "SHOULD", catalog.sourceWritable(),
                "쓰기 가능", catalog.sourceWritable() ? "쓰기 가능" : catalog.fromDir() ? "읽기 전용" : "jar 안의 기본 카탈로그",
                catalog.sourceWritable() ? null : "원본을 고칠 수 없으면 사이트 온보딩·폐기와 파티션 변경이 거부됩니다 (원본을 먼저 고친다. §5.1)"));
        // 5. 카탈로그 파일 자체의 규칙
        String bridge = CatalogRules.bridgeMismatch(catalog.productionAcls());
        items.add(item("카탈로그", "bridgeContract", "bridge-{site} 권한이 계약(스펙 00 §6.5)과 같음", "MUST", bridge == null, "일치", bridge == null ? "일치" : bridge, null));
        List<String> prod = CatalogRules.productionViolations(catalog.productionAcls());
        items.add(item("카탈로그", "production", "운영 카탈로그 규칙 (dev-test 없음, iiot.cmd.request.* 쓰기는 c10-command 만)", "MUST",
                prod.isEmpty(), "위반 0건", prod.isEmpty() ? "위반 0건" : String.join(" / ", prod), null));
        boolean overlay = !catalog.overlays().isEmpty();
        items.add(item("카탈로그", "overlay", "개발 덧씌움 미사용", "SHOULD", !overlay, "없음", overlay ? String.join(",", catalog.overlays()) : "없음",
                overlay ? "개발 환경 전용 계정(dev-test 등)이 적용 대상에 들어 있습니다. 운영 설치에서는 IIOT_CATALOG_OVERLAYS 를 비우세요" : null));
        boolean ver = ContractVersion.CURRENT.equals(area.contractVer()) && ContractVersion.CURRENT.equals(catalog.topics().contractVer());
        items.add(item("카탈로그", "contractVer", "계약 버전 일치 (kafka-area.yaml, topics.yaml, 계약 라이브러리)", "MUST", ver, ContractVersion.CURRENT,
                "area " + area.contractVer() + ", catalog " + catalog.topics().contractVer(), null));

        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("division", area.division());
        a.put("bootstrap", area.bootstrap());
        a.put("consoleBootstrap", catalog.bootstrap());
        a.put("controllers", area.cluster().controllers());
        a.put("brokers", area.cluster().brokers());
        a.put("replicationFactor", area.cluster().defaults().replicationFactor());
        a.put("minInsyncReplicas", area.cluster().defaults().minInsyncReplicas());
        a.put("authMode", area.authMode());
        a.put("contractVer", area.contractVer());
        a.put("catalogSource", catalog.source());
        a.put("overlays", catalog.overlays());
        a.put("areaFile", catalog.areaFile());
        out.put("area", a);
        out.put("bootstrapMode", bootstrap);
        out.put("connected", connected);
        out.put("mustFailed", items.stream().filter(i -> "MUST".equals(i.get("level")) && !Boolean.TRUE.equals(i.get("ok"))).count());
        out.put("shouldFailed", items.stream().filter(i -> "SHOULD".equals(i.get("level")) && !Boolean.TRUE.equals(i.get("ok"))).count());
        out.put("items", items);
        out.put("checkedAt", System.currentTimeMillis());
        return out;
    }

    /**
     * 기본 거부 확인. authorizer 의 super.users·allow.everyone.if.no.acl.found 는 브로커 설정 조회로 보이지 않으므로 동작으로 확인한다:
     * super user 가 아닌 kafka-console 인증서로 토픽 생성을 검증 요청(validateOnly, 실제로 만들지 않음)하면 거부되어야 한다.
     */
    private Map<String, Object> defaultDenyProbe() {
        String title = "기본 거부: ACL 에 없는 동작은 거부 (kafka-console 계정의 토픽 생성 시도)";
        try {
            clients.admin().createTopics(List.of(new NewTopic("iiot.console.deny-probe", 1, (short) 1)), new CreateTopicsOptions().validateOnly(true))
                    .all().get(TIMEOUT_S, TimeUnit.SECONDS);
            return item("클러스터 기준", "defaultDeny", title, "MUST", false, "거부", "허용됨",
                    "authorizer 가 기본 허용이거나 kafka-console 이 super user 입니다. allow.everyone.if.no.acl.found=false, super.users 를 확인하세요");
        } catch (Exception e) {
            Throwable root = e;
            while (root.getCause() != null) root = root.getCause();
            boolean denied = root instanceof org.apache.kafka.common.errors.AuthorizationException;
            return item("클러스터 기준", "defaultDeny", title, "MUST", denied, "거부", denied ? "거부 (" + root.getClass().getSimpleName() + ")"
                    : ClusterInspector.rootMessage(e), denied ? null : "확인하지 못했습니다");
        }
    }

    /** 카탈로그 최초 적용: 토픽(파티션 증가 제외)과 ACL(카탈로그 밖 ACL 은 그대로 둠). */
    public Map<String, Object> apply() throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        // 토픽과 ACL 을 관리자 접속 한 번으로 적용한다 (그 동안만 관리자 인증서를 연다. 스펙 05 §5.2)
        Map<String, Object> both = clients.withSuperuser("INSTALL_APPLY", "catalog", "초기 설정 마법사: 카탈로그 적용", su -> {
            ClusterInspector insp = new ClusterInspector(su);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("topics", catalogService.applyTopics(insp, null, false));
            m.put("acls", catalogService.applyAcls(insp, false));
            return m;
        });
        @SuppressWarnings("unchecked") Map<String, Object> topics = (Map<String, Object>) both.get("topics");
        @SuppressWarnings("unchecked") Map<String, Object> acls = (Map<String, Object>) both.get("acls");
        out.put("topics", topics);
        out.put("acls", acls);
        audit.ok("INSTALL_APPLY", "catalog", Map.of("topicsApplied", topics.get("applied"), "topicsFailed", topics.get("failed"),
                "aclsCreated", acls.get("createdCount")));
        audit.history("INSTALL", "초기 설정 마법사: 토픽 " + topics.get("applied") + "건, ACL " + acls.get("createdCount") + "건 적용", null);
        out.put("check", check());
        return out;
    }
}
