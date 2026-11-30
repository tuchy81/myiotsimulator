package com.myiot.hub.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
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

/** 인증 계약 (허브·사이트 공통): login / logout / me. */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthenticationManager authManager;
    private final SecurityContextRepository repo;

    public AuthController(AuthenticationManager authManager, SecurityContextRepository repo) {
        this.authManager = authManager;
        this.repo = repo;
    }

    public record LoginRequest(String username, String password) {}

    public record Me(String username, List<String> roles) {}

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest body, HttpServletRequest req, HttpServletResponse res) {
        try {
            Authentication auth = authManager.authenticate(new UsernamePasswordAuthenticationToken(body.username(), body.password()));
            SecurityContext ctx = SecurityContextHolder.createEmptyContext();
            ctx.setAuthentication(auth);
            SecurityContextHolder.setContext(ctx);
            req.getSession(true);
            repo.saveContext(ctx, req, res);
            return ResponseEntity.ok(me0(auth));
        } catch (AuthenticationException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "BAD_CREDENTIALS", "message", "사용자 또는 비밀번호가 틀렸습니다"));
        }
    }

    @PostMapping("/logout")
    public Map<String, Boolean> logout(HttpServletRequest req) {
        var s = req.getSession(false);
        if (s != null) s.invalidate();
        SecurityContextHolder.clearContext();
        return Map.of("ok", true);
    }

    @GetMapping("/me")
    public Me me(Authentication auth) {
        return me0(auth);
    }

    /** 가장 높은 역할 하나만 돌려준다(콘솔이 등급으로 비교). */
    private static Me me0(Authentication auth) {
        String top = auth.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                .map(a -> a.replace("ROLE_", ""))
                .filter(SecurityConfig.RANK::contains)
                .max((a, b) -> SecurityConfig.RANK.indexOf(a) - SecurityConfig.RANK.indexOf(b))
                .orElse("VIEWER");
        return new Me(auth.getName(), List.of(top));
    }
}
