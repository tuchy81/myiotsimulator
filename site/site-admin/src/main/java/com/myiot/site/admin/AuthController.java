package com.myiot.site.admin;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.GrantedAuthority;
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

    public AuthController(AuthenticationManager authManager, SecurityContextRepository repo) {
        this.authManager = authManager;
        this.repo = repo;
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
            return ResponseEntity.ok(me(auth));
        } catch (AuthenticationException e) {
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
    public Map<String, Object> me(Authentication auth) {
        List<String> roles = auth.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                .filter(a -> a.startsWith("ROLE_")).map(a -> a.substring(5)).toList();
        // 가장 높은 역할만 돌려준다 (UI는 순위로 비교)
        String top = SecurityConfig.RANK.stream().filter(roles::contains).reduce((a, b) -> b).orElse("VIEWER");
        return Map.of("username", auth.getName(), "roles", List.of(top));
    }
}
