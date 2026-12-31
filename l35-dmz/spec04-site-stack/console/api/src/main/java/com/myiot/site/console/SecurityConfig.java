package com.myiot.site.console;

import jakarta.servlet.DispatcherType;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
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
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * 세션 로그인과 역할 (스펙 04 §8.1·8.2, CONVENTIONS §6: 개발은 설정 파일 사용자, 운영은 Keycloak OIDC — OIDC 연동은 B07, 그때까지는
 * 운영 설치도 설정 파일 사용자를 쓰되 해시로만 받는다).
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
    UserDetailsService users(ConsoleProperties props, @Value("${console.install-profile:prod}") String installProfile) {
        return new InMemoryUserDetailsManager(parseUsers(props.users(), "dev".equals(installProfile)));
    }

    /** 운영 설치에서 받지 않는 비밀번호: 개발 계정 값과 흔한 기본값. 해시로 줘도 이 값이면 거부한다. */
    static final List<String> WEAK_PASSWORDS = List.of("admin", "operator", "viewer", "password", "changeme", "public");

    /**
     * 설정 파일 사용자 {@code 이름:비밀번호:역할}. 비밀번호가 {@code {bcrypt}…}처럼 {@code {id}}로 시작하면 해시로 본다(Spring Security의 위임 인코더).
     * 개발 설치(IIOT_INSTALL_PROFILE=dev)는 평문 개발 계정을 그대로 쓴다. 그 밖(운영 설치)에서는 평문 비밀번호와, 해시라도 개발 계정의
     * 비밀번호(이름과 같은 값, admin 등)인 사용자가 있으면 기동을 거부한다 (점검 A-04, AUDIT §5.3. 설치 도구 render.py도 같은 규칙으로 거부한다).
     */
    static List<UserDetails> parseUsers(List<String> users, boolean dev) {
        List<UserDetails> list = new ArrayList<>();
        PasswordEncoder enc = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        for (String u : users == null ? List.<String>of() : users) {
            int a = u.indexOf(':'), b = u.lastIndexOf(':');
            if (a <= 0 || b <= a + 1 || b == u.length() - 1) throw new IllegalArgumentException("console.users 항목은 이름:비밀번호:역할 이어야 합니다");
            String name = u.substring(0, a), secret = u.substring(a + 1, b), role = u.substring(b + 1);
            int rank = RANK.indexOf(role);
            if (rank < 0) throw new IllegalArgumentException("unknown role for console user " + name + ": " + role);
            boolean hashed = secret.startsWith("{") && secret.indexOf('}') > 1 && !secret.startsWith("{noop}");
            if (!dev) {
                if (!hashed) throw new IllegalStateException("console user " + name + ": 평문 비밀번호는 개발 설치(IIOT_INSTALL_PROFILE=dev)에서만 쓸 수 있습니다. "
                        + "운영 설치는 secretsFile의 CONSOLE_USERS에 {bcrypt} 해시로 주세요");
                List<String> weak = new ArrayList<>(WEAK_PASSWORDS);
                weak.add(name);
                for (String w : weak) {
                    if (enc.matches(w, secret)) throw new IllegalStateException("console user " + name + ": 개발 계정·기본값 비밀번호는 운영 설치에서 쓸 수 없습니다");
                }
            }
            list.add(User.withUsername(name).password(hashed ? secret : "{noop}" + secret).roles(RANK.subList(0, rank + 1).toArray(String[]::new)).build());
        }
        if (list.isEmpty()) throw new IllegalStateException("console.users 가 비어 있습니다 (로그인할 사용자가 없다)");
        return list;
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
