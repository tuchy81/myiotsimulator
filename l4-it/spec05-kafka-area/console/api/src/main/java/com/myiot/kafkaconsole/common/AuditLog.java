package com.myiot.kafkaconsole.common;

import com.myiot.contracts.Json;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** 감사 기록. 변경 동작은 모두 여기에 남긴다 (스펙 05 S5-11, CONVENTIONS §6 MUST). */
@Component
public class AuditLog {
    private final JdbcTemplate jdbc;

    public AuditLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void ok(String action, String target, Object detail) {
        record(currentUser(), currentRole(), action, target, "OK", detail);
    }

    public void failed(String action, String target, Object detail) {
        record(currentUser(), currentRole(), action, target, "FAILED", detail);
    }

    public void record(String actor, String role, String action, String target, String result, Object detail) {
        record(actor, role, action, target, result, null, detail);
    }

    /** 사유가 있는 기록 (v1.1 운영 조작. 변경 전후 값은 detail 의 before/after 에 넣는다). */
    public void record(String actor, String role, String action, String target, String result, String reason, Object detail) {
        jdbc.update("insert into audit_log(actor, role, action, target, result, reason, detail) values (?,?,?,?,?,?,?)",
                actor, role, action, target, result, reason, detail == null ? null : detail instanceof String s ? s : Json.writeString(detail));
    }

    public void ok(String action, String target, String reason, Object detail) {
        record(currentUser(), currentRole(), action, target, "OK", reason, detail);
    }

    public void failed(String action, String target, String reason, Object detail) {
        record(currentUser(), currentRole(), action, target, "FAILED", reason, detail);
    }

    public void denied(String action, String target, String reason, Object detail) {
        record(currentUser(), currentRole(), action, target, "DENIED", reason, detail);
    }

    public void history(String kind, String summary, Object detail) {
        jdbc.update("insert into apply_history(actor, kind, summary, detail) values (?,?,?,?)",
                currentUser(), kind, summary, detail == null ? null : Json.writeString(detail));
    }

    public List<Map<String, Object>> list(int limit, String action, String actor) {
        StringBuilder sql = new StringBuilder("select id, ts, actor, role, action, target, result, reason, detail from audit_log where 1=1");
        List<Object> args = new java.util.ArrayList<>();
        if (action != null && !action.isBlank()) { sql.append(" and action = ?"); args.add(action); }
        if (actor != null && !actor.isBlank()) { sql.append(" and actor = ?"); args.add(actor); }
        sql.append(" order by id desc limit ?");
        args.add(Math.min(Math.max(limit, 1), 1000));
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public static String currentUser() {
        var a = SecurityContextHolder.getContext().getAuthentication();
        return a == null ? "system" : a.getName();
    }

    public static String currentRole() {
        var a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null) return "system";
        return com.myiot.kafkaconsole.auth.RoleRules.top(a.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList());
    }
}
