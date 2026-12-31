package com.myiot.hub.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 개발용 인증 (CONVENTIONS §6: 운영은 Keycloak OIDC). /api/** 의 조회(GET)는 viewer 이상, 변경(POST·PUT·DELETE)은 operator 이상.
 * 사용자는 "이름:비밀번호:역할" 쉼표 목록 (hub.auth.users). HTTP Basic 만 받는다. 요청 속성 "actor" 에 사용자 이름을 남긴다 (감사 기록).
 * hub.auth.open-read=true 면 조회는 인증 없이 허용한다 (개발 기본. 서비스 간 조회용).
 */
public class DevAuthFilter extends OncePerRequestFilter {
    public static final String ACTOR = "actor";
    private static final List<String> ROLES = List.of("viewer", "operator", "admin");

    private record User(String password, String role) {}

    private final Map<String, User> users = new HashMap<>();
    private final boolean openRead;

    public DevAuthFilter(String spec, boolean openRead) {
        this.openRead = openRead;
        if (spec != null) for (String u : spec.split(",")) {
            String[] p = u.trim().split(":");
            if (p.length == 3 && ROLES.contains(p[2])) users.put(p[0], new User(p[1], p[2]));
        }
    }

    /** 이 사용자·역할이 요청 메서드에 충분한가. */
    public static boolean allowed(String method, String role) {
        int need = "GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method) ? 0 : 1;
        return role != null && ROLES.indexOf(role) >= need;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        return !req.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String method = req.getMethod();
        String h = req.getHeader("Authorization");
        String name = null;
        String role = null;
        if (h != null && h.startsWith("Basic ")) {
            try {
                String[] up = new String(Base64.getDecoder().decode(h.substring(6).trim()), StandardCharsets.UTF_8).split(":", 2);
                User u = users.get(up[0]);
                if (u != null && up.length == 2 && u.password().equals(up[1])) {
                    name = up[0];
                    role = u.role();
                }
            } catch (IllegalArgumentException e) {
                // 잘못된 base64
            }
        }
        boolean read = "GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method);
        if (name == null && read && openRead) {
            req.setAttribute(ACTOR, "anonymous");
            chain.doFilter(req, res);
            return;
        }
        if (name == null) {
            res.setHeader("WWW-Authenticate", "Basic realm=\"iiot-hub\"");
            res.sendError(401, "인증이 필요합니다");
            return;
        }
        if (!allowed(method, role)) {
            res.sendError(403, "권한이 없습니다 (" + role + ")");
            return;
        }
        req.setAttribute(ACTOR, name);
        chain.doFilter(req, res);
    }

    public static String actor(HttpServletRequest req) {
        Object a = req.getAttribute(ACTOR);
        return a == null ? "anonymous" : a.toString();
    }
}
