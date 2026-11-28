package com.myiot.site.admin;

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
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * 세션 로그인 (허브와 같은 계약). 역할 ADMIN > OPERATOR > VIEWER는 하위 권한을 함께 부여해 표현한다.
 * Rebirth·강제 종료는 OPERATOR, retain 삭제·STATE 재발행은 ADMIN (02 문서 §3.2).
 */
@Configuration
public class SecurityConfig {
    static final List<String> RANK = List.of("VIEWER", "OPERATOR", "ADMIN");

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http.csrf(c -> c.disable())
                .httpBasic(b -> b.disable())
                .formLogin(f -> f.disable())
                .authorizeHttpRequests(a -> a
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/api/auth/login", "/api/auth/logout").permitAll()
                        .requestMatchers(HttpMethod.DELETE, "/api/site/retained").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/site/bridge/state/republish").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/site/edges/*/rebirth").hasRole("OPERATOR")
                        .requestMatchers(HttpMethod.DELETE, "/api/site/clients/*").hasRole("OPERATOR")
                        .requestMatchers("/api/**").hasRole("VIEWER")
                        .anyRequest().permitAll())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) -> json(res, 401, "authentication required"))
                        .accessDeniedHandler((req, res, ex) -> json(res, 403, "forbidden")));
        return http.build();
    }

    private static void json(jakarta.servlet.http.HttpServletResponse res, int status, String msg) throws java.io.IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write("{\"message\":\"" + msg + "\"}");
    }

    @Bean
    UserDetailsService users(SiteAdminProperties props) {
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
}
