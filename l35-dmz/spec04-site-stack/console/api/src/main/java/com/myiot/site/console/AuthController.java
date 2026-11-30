package com.myiot.site.console;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.*;

/** POST /api/auth/login, POST /api/auth/logout, GET /api/auth/me. */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    record Login(String username, String password) {}

    private final AuthenticationManager authManager;
    private final SecurityContextRepository repo;
    private final AuditService audit;

    public AuthController(AuthenticationManager authManager, SecurityContextRepository repo, AuditService audit) {
        this.authManager = authManager;
        this.repo = repo;
        this.audit = audit;
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody Login body, HttpServletRequest req, HttpServletResponse res) {
        try {
            Authentication auth = authManager.authenticate(new UsernamePasswordAuthenticationToken(body.username(), body.password()));
            req.getSession(true);
            req.changeSessionId(); // 세션 고정 공격 방지
            SecurityContext ctx = SecurityContextHolder.createEmptyContext();
            ctx.setAuthentication(auth);
            SecurityContextHolder.setContext(ctx);
            repo.saveContext(ctx, req, res);
            audit.record(auth.getName(), SecurityConfig.topRole(auth), "LOGIN", null, null, true);
            return me(auth);
        } catch (AuthenticationException e) {
            audit.record(body.username(), null, "LOGIN", null, "bad credentials", false);
            return ResponseEntity.status(401).body(Map.of("message", "사용자 또는 비밀번호가 올바르지 않습니다"));
        }
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest req) {
        HttpSession s = req.getSession(false);
        if (s != null) s.invalidate();
        SecurityContextHolder.clearContext();
        return Map.of("ok", true);
    }

    @GetMapping("/me")
    public ResponseEntity<?> me(Authentication auth) {
        if (auth == null) return ResponseEntity.status(401).body(Map.of("message", "authentication required"));
        return ResponseEntity.ok(Map.of("username", auth.getName(), "role", String.valueOf(SecurityConfig.topRole(auth))));
    }
}
