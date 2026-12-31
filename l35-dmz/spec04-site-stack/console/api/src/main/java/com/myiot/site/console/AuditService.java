package com.myiot.site.console;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 감사 기록 (스펙 04 §8.2 MUST: 변경 동작은 모두 누가·언제·무엇을 남긴다).
 * 빠뜨리는 일이 없게 필터가 /api/** 의 GET이 아닌 요청을 모두 기록한다(역할 부족으로 거부된 시도도 FAIL로 남는다).
 * 컨트롤러는 detail()로 대상과 내용을 덧붙인다.
 * 예외는 둘이다 (점검 B-20): {@code POST …/config/validate}는 상태를 바꾸지 않는 검사라 기록하지 않는다. {@code /api/auth/**}는 필터가 아니라
 * {@link AuthController}가 LOGIN·LOGOUT으로 직접 기록한다(로그아웃은 세션을 지우기 전에 사용자를 읽어야 한다).
 * {@code …/config/import-csv}는 저장하지 않지만 설정 초안을 만드는 동작이라 기록한다.
 */
@Component
public class AuditService extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(AuditService.class);
    static final String ATTR_TARGET = "audit.target";
    static final String ATTR_DETAIL = "audit.detail";
    /** 기록하지 않는 POST: 상태를 바꾸지 않는 검사뿐이다. */
    static final Set<String> SKIP_SUFFIX = Set.of("/config/validate");

    private final Db db;

    public AuditService(Db db) {
        this.db = db;
    }

    public void record(String actor, String role, String action, String target, String detail, boolean ok) {
        try {
            db.update("insert into audit(ts, actor, role, action, target, detail, result) values (?,?,?,?,?,?,?)",
                    System.currentTimeMillis(), actor, role, action, target, detail, ok ? "OK" : "FAIL");
        } catch (RuntimeException e) {
            log.error("audit write failed: {} {} {} — {}", actor, action, target, e.toString());
        }
    }

    /** 현재 요청의 감사 기록에 대상과 내용을 붙인다. */
    public static void detail(String target, String detail) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a) {
            if (target != null) a.getRequest().setAttribute(ATTR_TARGET, target);
            if (detail != null) a.getRequest().setAttribute(ATTR_DETAIL, detail);
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        String p = req.getRequestURI();
        if (!p.startsWith("/api/") || p.startsWith("/api/auth/") || p.startsWith("/api/internal/")) return true;
        if (req.getMethod().equals("GET") || req.getMethod().equals("HEAD") || req.getMethod().equals("OPTIONS")) return true;
        return SKIP_SUFFIX.stream().anyMatch(p::endsWith);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, jakarta.servlet.FilterChain chain)
            throws java.io.IOException, jakarta.servlet.ServletException {
        try {
            chain.doFilter(req, res);
        } finally {
            // 보안 필터 체인 바깥에서 돈다(거부된 요청도 지나가게). 사용자는 세션에 저장된 인증에서 읽는다
            Authentication auth = null;
            jakarta.servlet.http.HttpSession session = req.getSession(false);
            if (session != null && session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY)
                    instanceof org.springframework.security.core.context.SecurityContext sc) auth = sc.getAuthentication();
            String actor = auth == null || "anonymousUser".equals(auth.getName()) ? null : auth.getName();
            Object target = req.getAttribute(ATTR_TARGET);
            Object detail = req.getAttribute(ATTR_DETAIL);
            int status = res.getStatus();
            String d = detail == null ? null : String.valueOf(detail);
            if (status >= 400) d = (d == null ? "" : d + " — ") + "HTTP " + status;
            record(actor, auth == null ? null : SecurityConfig.topRole(auth), req.getMethod() + " " + req.getRequestURI(),
                    target == null ? null : String.valueOf(target), d, status < 400);
        }
    }

    public List<Map<String, Object>> list(int limit, String actor, String action) {
        return db.rows("select id, ts, actor, role, action, target, detail, result from audit "
                        + "where (?::text is null or actor = ?) and (?::text is null or action ilike ?) order by id desc limit ?",
                actor, actor, action, action == null ? null : "%" + action + "%", Math.max(1, Math.min(limit, 2000)));
    }

    @Configuration
    static class Reg {
        /** 보안 필터 체인(순서 -100)보다 앞에 둔다: 401·403으로 거부된 시도도 기록에 남는다. */
        @org.springframework.context.annotation.Bean
        org.springframework.boot.web.servlet.FilterRegistrationBean<AuditService> auditFilter(AuditService f) {
            var r = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(f);
            r.setOrder(-200);
            return r;
        }
    }
}
