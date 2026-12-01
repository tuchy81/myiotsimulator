package com.myiot.kafkaconsole.auth;

import java.util.Collection;
import java.util.List;
import org.springframework.util.AntPathMatcher;

/**
 * API 경로별 최소 역할 (스펙 05 §6.2 표의 "최소 역할"). 위에서부터 먼저 맞는 규칙을 쓴다.
 * 역할 계층은 admin > operator > viewer. viewer 는 어떤 변경도 할 수 없다 (S5-11).
 */
public final class RoleRules {
    public static final List<String> RANK = List.of("viewer", "operator", "admin");

    public record Rule(String method, String pattern, String role) {}

    public static final List<Rule> RULES = List.of(
            // v1.1 운영 조작(§6.6)·사이트 폐기·클러스터 기준: admin
            new Rule("*", "/api/cluster/**", "admin"),
            new Rule("DELETE", "/api/topics/**", "admin"),
            new Rule("DELETE", "/api/sites/**", "admin"),
            new Rule("POST", "/api/groups/**", "admin"),
            new Rule("POST", "/api/dlq/purge", "admin"),
            new Rule("POST", "/api/unmapped/purge", "admin"),
            new Rule("*", "/api/edges/**", "admin"),
            // v1.1 키 흐름 추적(§6.7)은 레코드 뷰어(K7)와 같은 역할
            new Rule("GET", "/api/trace", "operator"),
            // K1 설치 점검, K3 토픽 카탈로그, K5 계정·ACL: admin
            new Rule("*", "/api/install/**", "admin"),
            new Rule("*", "/api/catalog/**", "admin"),
            new Rule("*", "/api/acls/**", "admin"),
            // K4 사이트 온보딩, K7 레코드 뷰어, K8 DLQ·미매핑: operator
            new Rule("*", "/api/sites/**", "operator"),
            new Rule("*", "/api/records/**", "operator"),
            new Rule("*", "/api/dlq/**", "operator"),
            new Rule("*", "/api/unmapped/**", "operator"),
            // K2 대시보드, K6 컨슈머 그룹, K9 스키마, K10 경보·감사: viewer (읽기만)
            new Rule("GET", "/api/overview", "viewer"),
            new Rule("GET", "/api/topics/**", "viewer"),
            new Rule("GET", "/api/groups/**", "viewer"),
            new Rule("GET", "/api/schemas/**", "viewer"),
            new Rule("GET", "/api/alerts/**", "viewer"),
            new Rule("GET", "/api/audit/**", "viewer"),
            new Rule("GET", "/api/auth/me", "viewer"),
            // 그 밖의 변경 동작(경보 확인, 스키마 동기화 재시도 …)은 operator 이상
            new Rule("*", "/api/**", "operator"));

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    private RoleRules() {}

    /** 이 요청에 필요한 최소 역할. /api 밖이면 null. */
    public static String requiredRole(String method, String path) {
        for (Rule r : RULES) {
            if ((r.method().equals("*") || r.method().equalsIgnoreCase(method)) && MATCHER.match(r.pattern(), path)) return r.role();
        }
        return null;
    }

    public static boolean allowed(String role, String method, String path) {
        String need = requiredRole(method, path);
        return need != null && RANK.indexOf(role) >= RANK.indexOf(need);
    }

    /** 권한 목록(ROLE_xxx)에서 가장 높은 역할. */
    public static String top(Collection<String> authorities) {
        String best = null;
        for (String a : authorities) {
            String r = a.replace("ROLE_", "");
            if (RANK.contains(r) && (best == null || RANK.indexOf(r) > RANK.indexOf(best))) best = r;
        }
        return best == null ? "viewer" : best;
    }
}
