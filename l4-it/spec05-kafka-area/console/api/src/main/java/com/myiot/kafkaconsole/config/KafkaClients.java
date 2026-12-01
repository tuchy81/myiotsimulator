package com.myiot.kafkaconsole.config;

import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaarea.catalog.KafkaTls;
import com.myiot.kafkaconsole.common.AuditLog;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 콘솔의 Kafka 접속 (스펙 05 §5, §5.2). 계정이 셋이다.
 * <ul>
 *   <li><b>kafka-console</b> (읽기 전용) — 평소 계정. {@link #admin()}, {@link #viewerConsumer} 가 이 계정이다.
 *       대시보드, 어긋남 검사, 레코드 뷰어, 랙, 키 흐름 추적이 모두 이 계정으로 나간다.</li>
 *   <li><b>kafka-console-maint</b> — §6.6 의 레코드 삭제와 폐기 엣지 키 정리를 실행하는 순간에만 연다 ({@link #withMaint}).</li>
 *   <li><b>iiot-kafka-admin</b> (슈퍼유저) — 위 두 계정의 ACL 로는 할 수 없는 동작(카탈로그·ACL 적용, 클러스터 기준 되돌리기,
 *       토픽 생성·삭제, 사이트 온보딩·폐기, 오프셋 재설정)을 하는 동안만 연다 ({@link #withSuperuser}).
 *       열 때마다 사용자·시각·동작·사유를 감사 기록과 admin_session 에 남긴다.</li>
 * </ul>
 * 프로듀서는 {@code ops.BirthTombstoneWriter} 한 곳에만 있다 (kafka-console-maint, iiot.device.birth.* 에 빈 값만).
 */
@Component
public class KafkaClients {
    /** 관리자·운영 조작 접속으로 하는 일. */
    public interface Work<T> {
        T run(Admin admin) throws Exception;
    }

    private final ConsoleProperties props;
    private final CatalogHolder catalog;
    private final AuditLog audit;
    private final JdbcTemplate jdbc;
    private volatile Admin admin;

    public KafkaClients(ConsoleProperties props, CatalogHolder catalog, AuditLog audit, JdbcTemplate jdbc) {
        this.props = props;
        this.catalog = catalog;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    /** 평소 계정(kafka-console, 읽기 전용)의 AdminClient. 변경 요청을 보내면 브로커가 거부한다. */
    public Admin admin() {
        Admin a = admin;
        if (a == null) {
            synchronized (this) {
                if (admin == null) admin = create(props.viewerCert(), props.viewerKey(), "kafka-console-readonly", "콘솔");
                a = admin;
            }
        }
        return a;
    }

    /** 읽기 전용 조회기. 변경 메서드는 {@link #withSuperuser} 안에서 받은 Admin 으로 만든 것만 성공한다. */
    public ClusterInspector inspector() {
        return new ClusterInspector(admin());
    }

    private Admin create(String cert, String key, String clientId, String label) {
        try {
            Map<String, Object> p = KafkaTls.clientProps(catalog.bootstrap(), cert, key, props.caCert());
            p.put("client.id", clientId);
            p.put("request.timeout.ms", 10_000);
            p.put("default.api.timeout.ms", 15_000);
            return Admin.create(p);
        } catch (IOException e) {
            throw new UncheckedIOException(label + " 인증서를 읽지 못했습니다: " + e.getMessage(), e);
        }
    }

    /**
     * 관리자(슈퍼유저) 인증서를 이 동작을 하는 동안만 연다 (스펙 05 §5.2).
     * 연 사실(사용자, 시각, 동작, 대상, 사유)을 감사 기록(ADMIN_CREDENTIAL_USE)과 admin_session 에 남긴다.
     */
    public <T> T withSuperuser(String operation, String target, String reason, Work<T> work) throws Exception {
        String actor = AuditLog.currentUser(), role = AuditLog.currentRole();
        long started = System.currentTimeMillis();
        Long id = jdbc.queryForObject("insert into admin_session(actor, role, operation, target, reason, started_at) values (?,?,?,?,?,?) returning id",
                Long.class, actor, role, operation, target, reason, new Timestamp(started));
        String result = "OK";
        try (Admin su = create(props.adminCert(), props.adminKey(), "kafka-console-admin-" + operation.toLowerCase(), "관리자")) {
            return work.run(su);
        } catch (Exception e) {
            result = "FAILED";
            throw e;
        } finally {
            long ended = System.currentTimeMillis();
            jdbc.update("update admin_session set ended_at = ?, result = ? where id = ?", new Timestamp(ended), result, id);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("principal", props.adminPrincipal());
            d.put("operation", operation);
            d.put("startedAt", started);
            d.put("endedAt", ended);
            d.put("sessionId", id);
            audit.record(actor, role, "ADMIN_CREDENTIAL_USE", target, result, reason, d);
        }
    }

    /** 운영 조작 계정(kafka-console-maint)을 이 조작을 실행하는 순간에만 연다 (스펙 05 §5 MUST). */
    public <T> T withMaint(String operation, Work<T> work) throws Exception {
        try (Admin m = create(props.maintCert(), props.maintKey(), "kafka-console-maint-" + operation.toLowerCase(), "운영 조작")) {
            return work.run(m);
        }
    }

    /** 운영 조작 계정의 접속 설정 (폐기 엣지 키 정리의 빈 값 기록용). */
    public Map<String, Object> maintProps(String clientId) {
        try {
            Map<String, Object> p = KafkaTls.clientProps(catalog.bootstrap(), props.maintCert(), props.maintKey(), props.caCert());
            p.put("client.id", clientId);
            return p;
        } catch (IOException e) {
            throw new UncheckedIOException("운영 조작 인증서를 읽지 못했습니다: " + e.getMessage(), e);
        }
    }

    /** 그룹이 없는 읽기 전용 컨슈머 (kafka-console). assign + seek 로만 쓴다. */
    public KafkaConsumer<String, byte[]> viewerConsumer(String clientId, int maxPollRecords) {
        try {
            Map<String, Object> p = KafkaTls.clientProps(catalog.bootstrap(), props.viewerCert(), props.viewerKey(), props.caCert());
            p.put("client.id", clientId);
            p.put("enable.auto.commit", false);
            p.put("auto.offset.reset", "none");
            p.put("max.poll.records", maxPollRecords);
            p.put("fetch.max.bytes", 8 * 1024 * 1024);
            p.put("max.partition.fetch.bytes", 1024 * 1024);
            p.put("request.timeout.ms", 10_000);
            p.put("default.api.timeout.ms", 10_000);
            p.put("key.deserializer", StringDeserializer.class);
            p.put("value.deserializer", ByteArrayDeserializer.class);
            return new KafkaConsumer<>(p);
        } catch (IOException e) {
            throw new UncheckedIOException("콘솔 인증서를 읽지 못했습니다: " + e.getMessage(), e);
        }
    }

    /** 평소 계정에 아직 권한이 없는지 (카탈로그의 ACL 을 적용하기 전). */
    public static boolean isUnauthorized(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.apache.kafka.common.errors.AuthorizationException) return true;
        }
        return false;
    }

    @PreDestroy
    void close() {
        if (admin != null) admin.close(Duration.ofSeconds(2));
    }
}
