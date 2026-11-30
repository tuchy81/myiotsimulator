package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.Json;
import com.myiot.contracts.payload.ConnectionPackage;
import com.myiot.contracts.tls.Pem;
import com.myiot.contracts.tls.TlsMaterial;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import org.springframework.stereotype.Service;

/**
 * 설치 뒤 초기 설정 마법사 (스펙 04 §3.3, D1). 6단계의 결과(통과·경고·실패)와 원인을 DB에 남기고, 실패한 단계부터 다시 실행할 수 있다.
 */
@Service
public class WizardService {
    public static final List<String> STEPS = List.of("preflight", "broker", "kafka", "pki", "registry", "postflight");
    static final Map<String, String> TITLES = Map.of("preflight", "사전 점검", "broker", "브로커 적용", "kafka", "Kafka 연결",
            "pki", "PKI 연결", "registry", "Harbor 미러", "postflight", "사후 점검");

    private final ConsoleProperties props;
    private final Db db;
    private final SiteConfig site;
    private final BrokerService broker;
    private final BridgeClient bridge;
    private final PostflightStub stub;
    private final Components components;

    public WizardService(ConsoleProperties props, Db db, SiteConfig site, BrokerService broker, BridgeClient bridge, PostflightStub stub, Components components) {
        this.props = props;
        this.db = db;
        this.site = site;
        this.broker = broker;
        this.bridge = bridge;
        this.stub = stub;
        this.components = components;
    }

    public Map<String, Object> state() {
        List<Map<String, Object>> steps = new ArrayList<>();
        for (int i = 0; i < STEPS.size(); i++) {
            String s = STEPS.get(i);
            Map<String, Object> row = db.row("select * from wizard_step where step = ?", s);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("step", s);
            m.put("order", i + 1);
            m.put("title", TITLES.get(s));
            m.put("status", row == null ? "PENDING" : row.get("status"));
            m.put("detail", row == null ? null : row.get("detail"));
            m.put("ranAt", row == null ? null : row.get("ranAt"));
            m.put("ranBy", row == null ? null : row.get("ranBy"));
            try {
                m.put("checks", row == null || row.get("checks") == null ? List.of() : Json.MAPPER.readTree((String) row.get("checks")));
            } catch (Exception e) {
                m.put("checks", List.of());
            }
            steps.add(m);
        }
        List<Map<String, Object>> versions = new ArrayList<>();
        for (Map<String, Object> c : components.status()) versions.add(Map.of("component", c.get("label"), "version", c.get("version") == null ? "-" : c.get("version")));
        versions.add(Map.of("component", "계약 버전 (contract_ver)", "version", ContractVersion.CURRENT));
        return Map.of("steps", steps, "versions", versions);
    }

    /** 한 단계를 실행하고 결과를 남긴다. 돌려주는 값은 그 단계의 상태(PASS, WARN, FAIL). */
    public synchronized String run(String step, String actor) {
        if (!STEPS.contains(step)) throw new IllegalArgumentException("unknown step " + step);
        save(step, "RUNNING", null, List.of(), actor);
        List<Check> checks;
        try {
            checks = switch (step) {
                case "preflight" -> preflight();
                case "broker" -> broker.apply(actor);
                case "kafka" -> kafka();
                case "pki" -> pki();
                case "registry" -> registry();
                default -> stub.run(actor);
            };
        } catch (RuntimeException e) {
            checks = List.of(Check.fail(TITLES.get(step), String.valueOf(e.getMessage())));
        }
        String status = Check.overall(checks);
        String detail = checks.stream().filter(c -> !c.status().equals("PASS")).map(c -> c.name() + ": " + c.detail()).reduce((a, b) -> a + " / " + b).orElse(null);
        save(step, status, detail, checks, actor);
        AuditService.detail("wizard/" + step, "run → " + status);
        return status;
    }

    /** PASS·WARN이 아닌 첫 단계부터 끝까지 실행한다. FAIL이 나오면 멈춘다. */
    public void runFromFirstFailed(String actor) {
        boolean started = false;
        for (String s : STEPS) {
            if (!started) {
                Map<String, Object> row = db.row("select status from wizard_step where step = ?", s);
                String st = row == null ? "PENDING" : (String) row.get("status");
                if (st.equals("PASS") || st.equals("WARN")) continue;
                started = true;
            }
            if (run(s, actor).equals("FAIL")) break;
        }
        if (!started) run("postflight", actor);
    }

    private void save(String step, String status, String detail, List<Check> checks, String actor) {
        db.update("insert into wizard_step(step, status, detail, checks, ran_at, ran_by) values (?,?,?,?,?,?) "
                        + "on conflict (step) do update set status = excluded.status, detail = excluded.detail, checks = excluded.checks, ran_at = excluded.ran_at, ran_by = excluded.ran_by",
                step, status, detail, Json.writeString(checks), System.currentTimeMillis(), actor);
    }

    // ---- 1. 사전 점검: DNS, 방화벽(F4 Kafka, F12 PKI 방향), 시각 동기, 디스크, 인증서 유효성 ----
    List<Check> preflight() {
        List<Check> c = new ArrayList<>();
        Map<String, String> v = site.values();
        if (!Files.isReadable(Path.of(props.siteFile()))) c.add(Check.warn("site.yaml", props.siteFile() + " 을 읽을 수 없어 기본값으로 점검합니다"));
        else c.add(Check.pass("site.yaml", "site " + v.get("site") + ", ra.mode " + v.getOrDefault("ra.mode", "pki")));
        if (v.get("site") != null && !props.site().equals(v.get("site"))) c.add(Check.fail("사이트 코드", "site.yaml " + v.get("site") + " ≠ 콘솔 " + props.site()));
        URI edgeUrl = URI.create(props.mqtt().edgeUrl());
        URI estUrl = URI.create(props.est().url());
        URI regUrl = URI.create(props.registry().url());
        for (String[] d : new String[][] {{"broker", v.getOrDefault("dns.broker", edgeUrl.getHost())}, {"ra", v.getOrDefault("dns.ra", estUrl.getHost())},
                {"registry", v.getOrDefault("dns.registry", regUrl.getHost())}}) {
            c.add(Check.of("DNS " + d[0], () -> d[1] + " → " + InetAddress.getByName(d[1]).getHostAddress()));
        }
        c.add(tcp("브로커 8883 (edge)", edgeUrl.getHost(), 8883));
        URI bridgeUrl = URI.create(props.mqtt().url());
        c.add(tcp("브로커 8884 (bridge)", bridgeUrl.getHost(), bridgeUrl.getPort() > 0 ? bridgeUrl.getPort() : 8884));
        c.add(tcp("C20 8443", estUrl.getHost(), estUrl.getPort() > 0 ? estUrl.getPort() : 8443));
        c.add(tcp("레지스트리", regUrl.getHost(), regUrl.getPort() > 0 ? regUrl.getPort() : 80));
        ConnectionPackage pkg = kafkaPackage();
        if (pkg == null) c.add(Check.warn("방화벽 F4 (DMZ → Kafka 9093)", "접속 패키지가 아직 없습니다 — 3단계에서 올린 뒤 다시 점검하세요"));
        else for (String hp : pkg.bootstrapServers().split(",")) {
            String[] p = hp.trim().split(":");
            c.add(tcp("방화벽 F4 (DMZ → Kafka)", p[0], p.length > 1 ? Integer.parseInt(p[1]) : 9093));
        }
        if ("dev".equals(props.est().mode())) c.add(Check.pass("방화벽 F12 (DMZ → 사내 PKI)", "ra.mode=dev: 사내 PKI를 쓰지 않습니다"));
        else {
            URI pki = URI.create(v.getOrDefault("ra.pkiUrl", "https://pki.hd.local/api"));
            c.add(tcp("방화벽 F12 (DMZ → 사내 PKI)", pki.getHost(), pki.getPort() > 0 ? pki.getPort() : 443));
        }
        c.add(clock(regUrl));
        try {
            long free = Files.getFileStore(Path.of("/")).getUsableSpace() / (1024 * 1024);
            c.add(free < 1024 ? Check.warn("디스크", "여유 " + free + " MB (1 GB 미만)") : Check.pass("디스크", "여유 " + free + " MB"));
        } catch (Exception e) {
            c.add(Check.warn("디스크", String.valueOf(e.getMessage())));
        }
        c.add(Check.of("브로커 서버 인증서", () -> serverCert(edgeUrl.getHost(), 8883)));
        c.add(Check.of("C20 서버 인증서", () -> serverCert(estUrl.getHost(), estUrl.getPort() > 0 ? estUrl.getPort() : 8443)));
        c.add(certFile("콘솔 클라이언트 인증서", props.mqtt().cert()));
        c.add(Check.of("번들 서명 키", () -> {
            Pem.privateKey(Path.of(props.signing().key()));
            return props.signing().key() + " (사이트 전용 키, 공개키는 엣지 신뢰 앵커에 넣는다)";
        }));
        return c;
    }

    private static Check tcp(String name, String host, int port) {
        return Check.of(name, () -> {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), 3000);
            }
            return host + ":" + port + " 연결됨";
        });
    }

    /** 시각 동기: 레지스트리 응답의 Date 헤더와 비교한다(초 단위). NTP 서버(chrony) 자체는 설치 문서의 몫. */
    private static Check clock(URI registry) {
        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            long t0 = System.currentTimeMillis();
            HttpResponse<Void> r = http.send(HttpRequest.newBuilder(registry.resolve("/v2/")).GET().build(), HttpResponse.BodyHandlers.discarding());
            long local = (t0 + System.currentTimeMillis()) / 2;
            String date = r.headers().firstValue("Date").orElse(null);
            if (date == null) return Check.warn("시각 동기", "비교할 Date 헤더가 없습니다");
            long remote = ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
            long skew = Math.abs(local - remote);
            return skew > 3000 ? Check.warn("시각 동기", "레지스트리와 " + skew + " ms 차이") : Check.pass("시각 동기", "차이 " + skew + " ms 이내 (초 단위 비교)");
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return Check.warn("시각 동기", "비교 실패: " + e.getMessage());
        }
    }

    private String serverCert(String host, int port) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, TlsMaterial.trustManagerFactory(Path.of(props.mqtt().ca())).getTrustManagers(), null);
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket()) {
            s.connect(new InetSocketAddress(host, port), 3000);
            javax.net.ssl.SSLParameters p = s.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS"); // SAN의 DNS 이름이 접속 주소와 같아야 한다 (스펙 00 §5.1)
            s.setSSLParameters(p);
            s.setSoTimeout(5000);
            try {
                s.startHandshake();
            } catch (javax.net.ssl.SSLHandshakeException e) {
                // 서버가 클라이언트 인증서를 요구해 끊는 것은 서버 인증서 검증 뒤다
                if (s.getSession().getPeerCertificates().length == 0) throw e;
            }
            X509Certificate cert = (X509Certificate) s.getSession().getPeerCertificates()[0];
            long days = (cert.getNotAfter().getTime() - System.currentTimeMillis()) / EdgeService.DAY;
            if (days < 30) throw new IllegalStateException("만료까지 " + days + "일");
            return host + ":" + port + " SAN 일치, 만료까지 " + days + "일";
        }
    }

    private static Check certFile(String name, String path) {
        return Check.of(name, () -> {
            X509Certificate cert = Pem.certificate(Path.of(path));
            long days = (cert.getNotAfter().getTime() - System.currentTimeMillis()) / EdgeService.DAY;
            if (days < 30) throw new IllegalStateException("만료까지 " + days + "일");
            return cert.getSubjectX500Principal().getName() + ", 만료까지 " + days + "일";
        });
    }

    // ---- 3. Kafka 연결 ----
    public ConnectionPackage kafkaPackage() {
        Path f = Path.of(props.kafka().packageFile());
        if (!Files.isReadable(f)) return null;
        try {
            return Json.read(Files.readAllBytes(f), ConnectionPackage.class);
        } catch (Exception e) {
            return null;
        }
    }

    public static List<String> validatePackage(ConnectionPackage p, String site) {
        List<String> e = new ArrayList<>();
        if (p == null) return List.of("빈 패키지");
        if (!site.equals(p.site())) e.add("site " + p.site() + " ≠ " + site);
        if (p.bootstrapServers() == null || p.bootstrapServers().isBlank()) e.add("bootstrapServers 없음");
        if (!"mtls".equals(p.auth()) && !"plaintext".equals(p.auth())) e.add("auth는 mtls 또는 plaintext: " + p.auth());
        if ("mtls".equals(p.auth()) && (p.caCert() == null || !p.caCert().contains("BEGIN CERTIFICATE"))) e.add("caCert 없음");
        if ("mtls".equals(p.auth()) && p.principal() != null && !p.principal().equals("bridge-" + site)) e.add("principal " + p.principal() + " ≠ bridge-" + site);
        if (p.contractVer() != null && !p.contractVer().split("\\.")[0].equals(ContractVersion.CURRENT.split("\\.")[0])) e.add("contractVer " + p.contractVer() + " 호환 안 됨");
        ConnectionPackage.TopicSet need = ConnectionPackage.bridgeTopics(site);
        if (p.topics() == null || p.topics().write() == null || p.topics().read() == null) e.add("topics 없음");
        else {
            for (String t : need.write()) if (!p.topics().write().contains(t)) e.add("쓰기 토픽 없음: " + t);
            for (String t : need.read()) if (!p.topics().read().contains(t)) e.add("읽기 토픽 없음: " + t);
        }
        return e;
    }

    /** 접속 패키지를 가져와 브리지가 읽는 파일에 놓는다. 브리지는 파일이 바뀌면 다시 뜬다. */
    public Map<String, Object> importPackage(JsonNode body, String actor) {
        ConnectionPackage p;
        try {
            p = Json.MAPPER.treeToValue(body, ConnectionPackage.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("접속 패키지 JSON을 읽을 수 없습니다: " + e.getMessage());
        }
        List<String> errors = validatePackage(p, props.site());
        if (!errors.isEmpty()) throw new IllegalArgumentException("접속 패키지가 맞지 않습니다: " + errors);
        try {
            Path f = Path.of(props.kafka().packageFile());
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.write(tmp, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(body));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            throw new IllegalStateException("접속 패키지를 저장하지 못했습니다: " + e.getMessage());
        }
        db.setSetting("kafka.importedAt", String.valueOf(System.currentTimeMillis()));
        db.setSetting("kafka.importedBy", actor);
        AuditService.detail("kafka-package", "imported bootstrap=" + p.bootstrapServers() + " auth=" + p.auth());
        return packageView();
    }

    public Map<String, Object> packageView() {
        ConnectionPackage p = kafkaPackage();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("present", p != null);
        if (p != null) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("site", p.site());
            v.put("bootstrapServers", p.bootstrapServers());
            v.put("principal", p.principal());
            v.put("auth", p.auth());
            v.put("topics", p.topics());
            v.put("contractVer", p.contractVer());
            m.put("package", v);
        } else m.put("package", null);
        String at = db.setting("kafka.importedAt", null);
        m.put("importedAt", at == null ? null : Long.parseLong(at));
        m.put("importedBy", db.setting("kafka.importedBy", null));
        return m;
    }

    /**
     * 패키지 검증 + 브리지가 그 패키지로 Kafka에 붙어 토픽을 확인했는지(읽기·쓰기 토픽 describe) 본다.
     * 콘솔은 Kafka 주체가 아니라서(주체는 bridge-{site}) 직접 붙지 않는다. 실제 쓰기는 6단계(사후 점검)에서 확인된다.
     */
    List<Check> kafka() {
        List<Check> c = new ArrayList<>();
        ConnectionPackage p = kafkaPackage();
        if (p == null) {
            c.add(Check.fail("접속 패키지", "없음 — Kafka 콘솔이 내보낸 접속 패키지(JSON)를 올리세요"));
            return c;
        }
        List<String> errors = validatePackage(p, props.site());
        if (!errors.isEmpty()) {
            c.add(Check.fail("접속 패키지", String.join(", ", errors)));
            return c;
        }
        c.add(Check.pass("접속 패키지", p.bootstrapServers() + " (" + p.auth() + "), 쓰기 " + p.topics().write().size() + "개 · 읽기 " + p.topics().read().size() + "개 토픽"));
        JsonNode st = null;
        long until = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < until) {
            st = bridge.statusOrNull();
            if (st != null && "RUNNING".equals(st.path("phase").asText()) && p.bootstrapServers().equals(st.path("kafka").path("bootstrap").asText())) break;
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (st == null) c.add(Check.fail("브리지", "관리 API에 닿지 않습니다"));
        else if (!"RUNNING".equals(st.path("phase").asText()))
            c.add(Check.fail("토픽 읽기·쓰기 권한", "브리지 단계 " + st.path("phase").asText() + ": " + st.path("phaseDetail").asText("")));
        else {
            c.add(Check.pass("토픽 읽기·쓰기 권한", "브리지가 패키지의 토픽을 모두 확인했습니다 (describe)"));
            c.add(st.path("kafka").path("connected").asBoolean() ? Check.pass("Kafka 연결", "프로듀서 정상")
                    : Check.fail("Kafka 연결", st.path("kafka").path("lastError").asText("produce 실패")));
            c.add(st.path("downlink").path("running").asBoolean() ? Check.pass("하향 컨슈머", st.path("downlink").path("consumerGroup").asText())
                    : Check.warn("하향 컨슈머", st.path("downlink").path("lastError").asText("정지")));
        }
        return c;
    }

    // ---- 4. PKI 연결 ----
    List<Check> pki() {
        List<Check> c = new ArrayList<>();
        URI est = URI.create(props.est().url());
        c.add(Check.of("C20 cacerts", () -> {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, TlsMaterial.trustManagerFactory(Path.of(props.mqtt().ca())).getTrustManagers(), null);
            HttpResponse<String> r = HttpClient.newBuilder().sslContext(ctx).connectTimeout(Duration.ofSeconds(5)).build()
                    .send(HttpRequest.newBuilder(est.resolve("/.well-known/est/cacerts")).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalStateException("HTTP " + r.statusCode());
            return "PKCS#7 " + r.body().length() + "자";
        }));
        if ("dev".equals(props.est().mode())) c.add(Check.warn("발급 경로", "ra.mode=dev: 내장 개발 CA로 발급합니다 (운영 설치에서는 쓸 수 없음)"));
        else {
            URI pki = URI.create(site.value("ra.pkiUrl", "https://pki.hd.local/api"));
            Check reach = tcp("사내 PKI", pki.getHost(), pki.getPort() > 0 ? pki.getPort() : 443);
            c.add(reach);
            if (reach.status().equals("PASS")) c.add(Check.warn("발급 경로", "시험 CSR 발급은 사후 점검(6단계)의 EST 최초 발급으로 확인합니다"));
        }
        return c;
    }

    // ---- 5. Harbor 미러 ----
    List<Check> registry() {
        List<Check> c = new ArrayList<>();
        OciPublisher.HttpTransport reg = new OciPublisher.HttpTransport(props.registry().url());
        try {
            if (!reg.ping()) {
                c.add(Check.fail("미러 접속", props.registry().url() + " 이 200을 돌려주지 않습니다"));
                return c;
            }
        } catch (RuntimeException e) {
            c.add(Check.fail("미러 접속", String.valueOf(e.getMessage())));
            return c;
        }
        c.add(Check.pass("미러 접속", props.registry().url()));
        List<String> tags = reg.tags(BundleSpec.BUNDLE_REPO);
        List<String> rings = BundleSpec.RINGS.stream().filter(tags::contains).toList();
        if (rings.isEmpty()) c.add(Check.warn("상위 저장소 복제", BundleSpec.BUNDLE_REPO + " 에 링 태그가 없습니다 — 상위(" + props.registry().upstream()
                + ") 복제를 확인하거나 hello 번들을 직접 올리세요"));
        else c.add(Check.pass("상위 저장소 복제", BundleSpec.BUNDLE_REPO + " 링 태그 " + rings));
        return c;
    }

    public String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }
}
