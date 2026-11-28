package com.myiot.hub.registry;

import com.myiot.contracts.IdRules;
import com.myiot.hub.common.ApiException;
import com.myiot.hub.common.AuditLog;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** C11 레지스트리: site / edge / device 등록, 토픽 프로비저닝, 인증서 발급. */
@Service
public class RegistryService {
    public enum CertKind { EDGE, BRIDGE, SITE_ADMIN, BROKER_SERVER }

    public record Bundle(String filename, byte[] zip) {}

    private static final Duration VALIDITY = Duration.ofDays(365);
    private final JdbcTemplate jdbc;
    private final TopicProvisioner topics;
    private final CertificateIssuer issuer;
    private final AuditLog audit;

    public RegistryService(JdbcTemplate jdbc, TopicProvisioner topics, CertificateIssuer issuer, AuditLog audit) {
        this.jdbc = jdbc;
        this.topics = topics;
        this.issuer = issuer;
        this.audit = audit;
    }

    // ---------- site ----------

    public List<Map<String, Object>> sites() {
        return jdbc.queryForList("""
                select s.*, (select count(*) from edge_node e where e.site_code = s.site_code and e.status <> 'RETIRED') as edge_count
                from site s order by s.site_code""");
    }

    public Map<String, Object> site(String code) {
        var l = jdbc.queryForList("select * from site where site_code = ?", code);
        if (l.isEmpty()) throw ApiException.notFound("site " + code);
        return l.get(0);
    }

    public List<String> siteCodes() {
        return jdbc.queryForList("select site_code from site where status <> 'RETIRED' order by 1", String.class);
    }

    /** 사이트 등록 → 사이트 토픽 4종 생성 (01 §2.3). */
    public Map<String, Object> createSite(String code, String name, String brokerEndpoint) {
        IdRules.requireNodeId(code, "site_code");
        validateEndpoint(brokerEndpoint);
        if (!jdbc.queryForList("select 1 from site where site_code = ?", code).isEmpty()) {
            throw ApiException.conflict("SITE_EXISTS", "site " + code + " already exists");
        }
        jdbc.update("insert into site(site_code, name, broker_endpoint) values (?,?,?)", code, name, brokerEndpoint);
        audit.record("SITE_CREATE", code, Map.of("brokerEndpoint", brokerEndpoint));
        Map<String, Object> out = new LinkedHashMap<>(site(code));
        out.put("provisioning", provision(code));
        return out;
    }

    public Map<String, Object> updateSite(String code, String name, String brokerEndpoint, String status) {
        site(code);
        if (brokerEndpoint != null) validateEndpoint(brokerEndpoint);
        jdbc.update("update site set name = coalesce(?, name), broker_endpoint = coalesce(?, broker_endpoint), status = coalesce(?, status) where site_code = ?",
                name, brokerEndpoint, status, code);
        audit.record("SITE_UPDATE", code, Map.of("name", String.valueOf(name), "brokerEndpoint", String.valueOf(brokerEndpoint)));
        return site(code);
    }

    public List<TopicProvisioner.Result> provision(String code) {
        site(code);
        var r = topics.ensure(TopicProvisioner.siteTopics(code));
        if (TopicProvisioner.allOk(r)) jdbc.update("update site set topics_provisioned_at = now() where site_code = ?", code);
        return r;
    }

    private static void validateEndpoint(String ep) {
        try {
            URI u = URI.create(ep);
            if (!"mqtts".equals(u.getScheme()) || u.getHost() == null) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("BAD_ENDPOINT", "broker_endpoint must look like mqtts://host:8883");
        }
    }

    // ---------- edge ----------

    public List<Map<String, Object>> edges(String site) {
        return site == null
                ? jdbc.queryForList(EDGE_SQL + " order by e.edge_node_id")
                : jdbc.queryForList(EDGE_SQL + " where e.site_code = ? order by e.edge_node_id", site);
    }

    private static final String EDGE_SQL = """
            select e.*, (select count(*) from device d where d.edge_node_id = e.edge_node_id) as device_count
            from edge_node e""";

    public Map<String, Object> edge(String id) {
        var l = jdbc.queryForList(EDGE_SQL + " where e.edge_node_id = ?", id);
        if (l.isEmpty()) throw ApiException.notFound("edge " + id);
        Map<String, Object> e = new LinkedHashMap<>(l.get(0));
        e.put("devices", devices(id));
        e.put("births", jdbc.queryForList(
                "select device_id, metrics::text as metrics, birth_ts, updated_at from device_birth where edge_node_id = ? order by device_id", id));
        return e;
    }

    public Map<String, Object> createEdge(String id, String site, String description) {
        IdRules.requireNodeId(id, "edge_node_id");
        site(site);
        if (!jdbc.queryForList("select 1 from edge_node where edge_node_id = ?", id).isEmpty()) {
            throw ApiException.conflict("EDGE_EXISTS", "edge " + id + " already exists");
        }
        jdbc.update("insert into edge_node(edge_node_id, site_code, description) values (?,?,?)", id, site, description);
        audit.record("EDGE_CREATE", id, Map.of("site", site));
        return edge(id);
    }

    public Map<String, Object> updateEdge(String id, String description, String status) {
        edge(id);
        jdbc.update("update edge_node set description = coalesce(?, description), status = coalesce(?, status) where edge_node_id = ?",
                description, status, id);
        audit.record("EDGE_UPDATE", id, Map.of("status", String.valueOf(status)));
        return edge(id);
    }

    // ---------- device ----------

    public List<Map<String, Object>> devices(String edge) {
        return edge == null
                ? jdbc.queryForList("select d.*, e.site_code from device d join edge_node e using (edge_node_id) order by 1, 2")
                : jdbc.queryForList("select d.*, e.site_code from device d join edge_node e using (edge_node_id) where d.edge_node_id = ? order by 2", edge);
    }

    public Map<String, Object> setDeviceStatus(String edge, String device, String status) {
        int n = jdbc.update("update device set status = ? where edge_node_id = ? and device_id = ?", status, edge, device);
        if (n == 0) throw ApiException.notFound("device " + edge + "/" + device);
        audit.record("DEVICE_" + status, edge + "/" + device, null);
        return jdbc.queryForMap("select * from device where edge_node_id = ? and device_id = ?", edge, device);
    }

    public Map<String, Object> createDevice(String edge, String device, String protocol, String description) {
        edge(edge);
        IdRules.requireNodeId(device, "device_id");
        jdbc.update("""
                insert into device(edge_node_id, device_id, protocol, description, status) values (?,?,?,?,'REGISTERED')
                on conflict (edge_node_id, device_id) do update set protocol = excluded.protocol, description = excluded.description, status = 'REGISTERED'""",
                edge, device, protocol, description);
        return jdbc.queryForMap("select * from device where edge_node_id = ? and device_id = ?", edge, device);
    }

    /** C09가 DBIRTH 수신 시 호출. 미등록 장치는 DISCOVERED로 만든다. 등록되지 않은 엣지면 false. */
    public boolean discoverDevice(String edge, String device) {
        if (jdbc.queryForList("select 1 from edge_node where edge_node_id = ?", edge).isEmpty()) return false;
        jdbc.update("""
                insert into device(edge_node_id, device_id, status, first_seen, last_birth) values (?,?,'DISCOVERED', now(), now())
                on conflict (edge_node_id, device_id) do update set last_birth = now(), first_seen = coalesce(device.first_seen, now())""",
                edge, device);
        jdbc.update("update edge_node set status = 'ACTIVE' where edge_node_id = ? and status = 'REGISTERED'", edge);
        return true;
    }

    // ---------- certificates ----------

    public List<Map<String, Object>> certs(String site) {
        return site == null
                ? jdbc.queryForList("select * from issued_cert order by not_before desc")
                : jdbc.queryForList("select * from issued_cert where site_code = ? order by not_before desc", site);
    }

    /** C11 등록값과 대조한 뒤에만 발급한다. 키는 저장하지 않는다(ZIP 1회 다운로드). */
    @Transactional
    public Bundle issue(CertKind kind, String site, String edgeId) throws Exception {
        Map<String, Object> s = site(site);
        if ("RETIRED".equals(s.get("status"))) throw ApiException.badRequest("SITE_RETIRED", "site " + site + " is retired");
        String endpoint = (String) s.get("broker_endpoint");
        String cn;
        String[] san;
        CertificateIssuer.Usage usage = CertificateIssuer.Usage.CLIENT;
        switch (kind) {
            case EDGE -> {
                if (edgeId == null) throw ApiException.badRequest("EDGE_REQUIRED", "edgeNodeId is required");
                var e = jdbc.queryForList("select site_code, status from edge_node where edge_node_id = ?", edgeId);
                if (e.isEmpty()) throw ApiException.badRequest("EDGE_NOT_REGISTERED", "edge " + edgeId + " is not registered");
                if (!site.equals(e.get(0).get("site_code"))) {
                    throw ApiException.badRequest("SITE_MISMATCH", "edge " + edgeId + " belongs to " + e.get(0).get("site_code"));
                }
                if ("RETIRED".equals(e.get(0).get("status"))) throw ApiException.badRequest("EDGE_RETIRED", "edge " + edgeId + " is retired");
                cn = edgeId;
                san = new String[] {"URI:urn:iiot:" + site + ":" + edgeId};
            }
            case BRIDGE -> {
                cn = "bridge-" + site;
                san = new String[] {"URI:urn:iiot:" + site + ":" + cn};
            }
            case SITE_ADMIN -> {
                cn = "site-admin-" + site;
                san = new String[] {"URI:urn:iiot:" + site + ":" + cn};
            }
            case BROKER_SERVER -> {
                cn = URI.create(endpoint).getHost();
                san = new String[] {"DNS:" + cn, "DNS:site-broker"};
                usage = CertificateIssuer.Usage.SERVER;
            }
            default -> throw new IllegalStateException();
        }
        CertificateIssuer.Issued c = issuer.issue(cn, usage, VALIDITY, san);
        jdbc.update("insert into issued_cert(serial, subject_cn, san_uri, kind, site_code, not_before, not_after, issued_by) values (?,?,?,?,?,?,?,?)",
                c.serial(), cn, String.join(",", san), kind.name(), site, Timestamp.from(c.notBefore()), Timestamp.from(c.notAfter()), AuditLog.currentUser());
        if (kind == CertKind.EDGE) {
            jdbc.update("update edge_node set cert_serial = ?, cert_not_after = ? where edge_node_id = ?", c.serial(), Timestamp.from(c.notAfter()), edgeId);
        }
        audit.record("CERT_ISSUE", cn, Map.of("kind", kind.name(), "serial", c.serial(), "site", site));

        String base = kind == CertKind.BROKER_SERVER ? "server" : "client";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            put(z, base + ".crt", c.certPem());
            put(z, base + ".key", c.keyPem());
            put(z, "ca.crt", c.caPem());
            if (kind == CertKind.EDGE) {
                // group_id·edge_node_id는 넣지 않는다 (인증서 SAN이 원천)
                put(z, ".env", "IIOT_BROKER_URL=" + endpoint + "\nIIOT_LOCAL_BUS_URL=tcp://local-bus:1883\n");
            }
        }
        return new Bundle(cn + "-" + kind.name().toLowerCase().replace('_', '-') + ".zip", bos.toByteArray());
    }

    public void revokeCert(String serial) {
        int n = jdbc.update("update issued_cert set revoked_at = now() where serial = ? and revoked_at is null", serial);
        if (n == 0) throw ApiException.notFound("active cert " + serial);
        audit.record("CERT_REVOKE", serial, null);
    }

    private static void put(ZipOutputStream z, String name, String content) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(content.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }
}
