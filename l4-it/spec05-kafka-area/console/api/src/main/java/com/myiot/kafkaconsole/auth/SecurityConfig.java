package com.myiot.kafkaconsole.auth;

import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.ConsoleProperties;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * 세션 기반 JSON 로그인. 개발 환경에서는 Keycloak OIDC 대신 설정 파일 사용자를 쓴다 (CONVENTIONS §6).
 * 역할 계층 admin > operator > viewer 는 사용자에게 하위 역할을 함께 주어 표현한다.
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, SecurityContextRepository repo, AuditLog audit) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .securityContext(c -> c.securityContextRepository(repo))
                .authorizeHttpRequests(a -> {
                    a.requestMatchers("/actuator/health/**", "/actuator/health", "/actuator/prometheus", "/actuator/info").permitAll();
                    a.requestMatchers("/api/auth/login", "/api/auth/logout").permitAll();
                    a.requestMatchers("/api/docs/**", "/api/docs", "/api/swagger-ui/**", "/api/swagger-ui.html").permitAll();
                    for (RoleRules.Rule r : RoleRules.RULES) {
                        if (r.method().equals("*")) a.requestMatchers(r.pattern()).hasRole(r.role());
                        else a.requestMatchers(HttpMethod.valueOf(r.method()), r.pattern()).hasRole(r.role());
                    }
                    a.anyRequest().denyAll();
                })
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                        .accessDeniedHandler((req, res, ex) -> {
                            // 권한 밖의 변경 시도도 감사 기록에 남긴다
                            if (!"GET".equalsIgnoreCase(req.getMethod())) {
                                try {
                                    audit.record(AuditLog.currentUser(), AuditLog.currentRole(), "DENIED",
                                            req.getMethod() + " " + req.getRequestURI(), "DENIED", null);
                                } catch (Exception ignored) {
                                    // 감사 기록 실패가 응답을 막지 않게 한다
                                }
                            }
                            res.setStatus(403);
                            res.setContentType("application/json;charset=UTF-8");
                            res.getWriter().write("{\"code\":\"FORBIDDEN\",\"message\":\"권한이 없습니다\"}");
                        }))
                .build();
    }

    @Bean
    UserDetailsService users(ConsoleProperties props) {
        List<UserDetails> list = new ArrayList<>();
        for (ConsoleProperties.User u : props.users()) {
            int rank = RoleRules.RANK.indexOf(u.role());
            if (rank < 0) throw new IllegalArgumentException("unknown role " + u.role());
            list.add(User.withUsername(u.username()).password("{noop}" + u.password())
                    .roles(RoleRules.RANK.subList(0, rank + 1).toArray(String[]::new)).build());
        }
        return new InMemoryUserDetailsManager(list);
    }

    @Bean
    AuthenticationManager authenticationManager(UserDetailsService uds) {
        DaoAuthenticationProvider p = new DaoAuthenticationProvider();
        p.setUserDetailsService(uds);
        return new ProviderManager(p);
    }
}
