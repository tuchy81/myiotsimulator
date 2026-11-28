package com.myiot.hub.common;

import com.myiot.contracts.Json;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** 위험 동작 감사 기록 (인증서 발급, 폐기, 명령, 킬 스위치 …). */
@Component
public class AuditLog {
    private final JdbcTemplate jdbc;

    public AuditLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(String action, String target, Object detail) {
        jdbc.update("insert into audit_log(actor, action, target, detail) values (?,?,?,?)",
                currentUser(), action, target, detail == null ? null : Json.writeString(detail));
    }

    public static String currentUser() {
        var a = SecurityContextHolder.getContext().getAuthentication();
        return a == null ? "system" : a.getName();
    }
}
