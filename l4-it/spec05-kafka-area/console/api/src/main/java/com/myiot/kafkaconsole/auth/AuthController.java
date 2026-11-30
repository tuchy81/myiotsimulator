package com.myiot.kafkaconsole.auth;

import com.myiot.kafkaconsole.common.AuditLog;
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

/** 로그인 / 로그아웃 / 내 정보. */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthenticationManager authManager;
    private final SecurityContextRepository repo;
    private final AuditLog audit;

    public AuthController(AuthenticationManager authManager, SecurityContextRepository repo, AuditLog audit) {
        this.authManager = authManager;
        this.repo = repo;
        this.audit = audit;
    }

    public record LoginRequest(String username, String password) {}

    public record Me(String username, String role, List<String> roles) {}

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
            audit.record(String.valueOf(body.username()), null, "LOGIN", null, "FAILED", null);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", "BAD_CREDENTIALS", "message", "사용자 또는 비밀번호가 틀렸습니다"));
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

    private static Me me0(Authentication auth) {
        String top = RoleRules.top(auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList());
        return new Me(auth.getName(), top, RoleRules.RANK.subList(0, RoleRules.RANK.indexOf(top) + 1));
    }
}
