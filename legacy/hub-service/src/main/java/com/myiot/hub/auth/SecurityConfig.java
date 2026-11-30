package com.myiot.hub.auth;

import com.myiot.hub.common.HubProperties;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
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
 * 세션 기반 JSON 로그인 (MVP). 미인증 /api/** 는 401, 리다이렉트 없음.
 * 역할 계층 ADMIN > OPERATOR > VIEWER는 사용자에게 하위 역할을 함께 부여해 표현한다.
 */
@Configuration
@EnableMethodSecurity
public class SecurityConfig {
    static final List<String> RANK = List.of("VIEWER", "OPERATOR", "ADMIN");

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, SecurityContextRepository repo) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .securityContext(c -> c.securityContextRepository(repo))
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/actuator/health/**", "/actuator/health", "/actuator/prometheus", "/actuator/info").permitAll()
                        .requestMatchers("/api/auth/login").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().denyAll())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                        .accessDeniedHandler((req, res, ex) -> {
                            res.setStatus(403);
                            res.setContentType("application/json");
                            res.getWriter().write("{\"code\":\"FORBIDDEN\",\"message\":\"권한이 없습니다\"}");
                        }))
                .build();
    }

    @Bean
    UserDetailsService users(HubProperties props) {
        List<UserDetails> list = new ArrayList<>();
        for (HubProperties.User u : props.users()) {
            int rank = RANK.indexOf(u.role());
            if (rank < 0) throw new IllegalArgumentException("unknown role " + u.role());
            list.add(User.withUsername(u.username()).password("{noop}" + u.password())
                    .roles(RANK.subList(0, rank + 1).toArray(String[]::new)).build());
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
