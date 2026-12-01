package com.myiot.kafkaconsole.site;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SiteRepository {
    private final JdbcTemplate jdbc;

    public SiteRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 등록된 모든 사이트 (중지 포함). 토픽은 중지 뒤에도 남기므로 카탈로그 비교 대상이다. */
    public List<String> allCodes() {
        return jdbc.queryForList("select site_code from site order by site_code", String.class);
    }

    /** 계정·ACL 이 있어야 하는 사이트. */
    public List<String> activeCodes() {
        return jdbc.queryForList("select site_code from site where status = 'ACTIVE' order by site_code", String.class);
    }

    public List<Map<String, Object>> all() {
        return jdbc.queryForList("select * from site order by site_code");
    }

    public Map<String, Object> find(String site) {
        List<Map<String, Object>> l = jdbc.queryForList("select * from site where site_code = ?", site);
        return l.isEmpty() ? null : l.get(0);
    }

    public void insert(String site, String actor) {
        jdbc.update("insert into site(site_code, status, created_by) values (?, 'ACTIVE', ?)", site, actor);
    }

    public void setStatus(String site, String status) {
        jdbc.update("update site set status = ?, stopped_at = case when ? = 'STOPPED' then now() else null end where site_code = ?",
                status, status, site);
    }

    public void insert(String site, String status, String actor) {
        jdbc.update("insert into site(site_code, status, created_by, stopped_at) values (?, ?, ?, case when ? = 'STOPPED' then now() else null end)",
                site, status, actor, status);
    }

    public void delete(String site) {
        jdbc.update("delete from site where site_code = ?", site);
    }

    public void bridgeCert(String site, String pem, String subject, java.sql.Timestamp notAfter, String actor) {
        jdbc.update("update site set bridge_cert_pem = ?, bridge_cert_subject = ?, bridge_cert_not_after = ?, bridge_cert_registered_by = ?, "
                + "bridge_cert_registered_at = now() where site_code = ?", pem, subject, notAfter, actor, site);
    }

    public void received(String site, long rawRecords, Long lastTsMs) {
        jdbc.update("update site set raw_records = ?, first_received_at = coalesce(first_received_at, now()), "
                        + "last_received_at = coalesce(?, last_received_at) where site_code = ?",
                rawRecords, lastTsMs == null ? null : new Timestamp(lastTsMs), site);
    }
}
