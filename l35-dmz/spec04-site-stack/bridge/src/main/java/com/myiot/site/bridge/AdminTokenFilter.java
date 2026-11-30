package com.myiot.site.bridge;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** /admin/** 는 내부 전용이다 (스펙 04 §5.3). X-Admin-Token이 맞아야 한다(사이트 콘솔만 안다). */
@Component
public class AdminTokenFilter extends OncePerRequestFilter {
    private final byte[] token;

    public AdminTokenFilter(BridgeProperties props) {
        this.token = props.adminToken().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        return !req.getRequestURI().startsWith("/admin");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String h = req.getHeader("X-Admin-Token");
        if (h == null || !MessageDigest.isEqual(token, h.getBytes(StandardCharsets.UTF_8))) {
            res.setStatus(401);
            res.setContentType("application/json");
            res.getWriter().write("{\"message\":\"invalid X-Admin-Token\"}");
            return;
        }
        chain.doFilter(req, res);
    }
}
