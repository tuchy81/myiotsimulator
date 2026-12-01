package com.myiot.site.console;

import jakarta.servlet.DispatcherType;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * 세션 로그인과 역할 (스펙 04 §8.1·8.2, CONVENTIONS §6: 개발은 설정 파일 사용자, 운영은 Keycloak OIDC).
 * 역할 admin > operator > viewer는 하위 권한을 함께 부여해 표현한다.
 * 규칙: 읽기(GET)는 viewer, 변경은 화면별 최소 역할(D1·D5·D6·D9 admin, D3·D4·D7·D8·D10 operator).
 * v1.1: 어긋남 되돌리기·retained 삭제·세션 큐 비우기(/api/broker/**)는 admin, 메시지 흐름 추적 시작·중지(/api/edges/{edge}/trace)는 operator.
 */
@Configuration
public class SecurityConfig {
    static final List<String> RANK = List.of("viewer", "operator", "admin");

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http.csrf(c -> c.disable())
                .httpBasic(b -> b.disable())
                .formLogin(f -> f.disable())
                .authorizeHttpRequests(a -> a
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/prometheus",
                                "/api/auth/login", "/api/auth/logout", "/api/internal/**").permitAll()
                        // admin: 설치 점검(D1), 브로커(D5), 브리지(D6), 예외 소스(D9), 엣지 삭제
                        .requestMatchers(HttpMethod.POST, "/api/preflight/**", "/api/postflight/**", "/api/wizard/**", "/api/kafka/**",
                                "/api/broker/**", "/api/bridge/**", "/api/ext/**").hasRole("admin")
                        .requestMatchers(HttpMethod.PUT, "/api/broker/**", "/api/ext/**").hasRole("admin")
                        .requestMatchers(HttpMethod.DELETE, "/api/ext/**", "/api/edges/*", "/api/broker/**").hasRole("admin")
                        // operator: 엣지(D3), 온보딩(D4), 인증서(D7), 배포(D8), 경보 확인(D10)
                        .requestMatchers(HttpMethod.GET, "/api/registry/export").hasRole("operator")
                        .requestMatchers(HttpMethod.GET, "/api/**").hasRole("viewer")
                        .requestMatchers("/api/**").hasRole("operator")
                        .anyRequest().permitAll())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) -> json(res, 401, "authentication required"))
                        .accessDeniedHandler((req, res, ex) -> json(res, 403, "forbidden: 역할이 부족합니다")));
        return http.build();
    }

    private static void json(jakarta.servlet.http.HttpServletResponse res, int status, String msg) throws java.io.IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        res.getWriter().write("{\"message\":\"" + msg + "\"}");
    }

    @Bean
    UserDetailsService users(ConsoleProperties props) {
        List<UserDetails> list = new ArrayList<>();
        for (String u : props.users()) {
            String[] p = u.split(":", 3);
            int rank = RANK.indexOf(p[2]);
            if (rank < 0) throw new IllegalArgumentException("unknown role in " + u);
            list.add(User.withUsername(p[0]).password("{noop}" + p[1]).roles(RANK.subList(0, rank + 1).toArray(String[]::new)).build());
        }
        return new InMemoryUserDetailsManager(list);
    }

    @Bean
    AuthenticationManager authenticationManager(UserDetailsService uds) {
        DaoAuthenticationProvider p = new DaoAuthenticationProvider();
        p.setUserDetailsService(uds);
        return new ProviderManager(p);
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    /** 가장 높은 역할. */
    public static String topRole(Authentication auth) {
        if (auth == null) return null;
        List<String> roles = auth.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                .filter(a -> a.startsWith("ROLE_")).map(a -> a.substring(5)).toList();
        return RANK.stream().filter(roles::contains).reduce((a, b) -> b).orElse(null);
    }
}
