package com.myiot.site.console;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.myiot.contracts.Json;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/** 점검(AUDIT-2026-12-31) 수정 항목의 단위 시험: A-04 콘솔 사용자, B-17 ext 소스, B-18 버전, B-19 중복 등록, B-20 감사 기록. */
class AuditFixesTest {
    static final String EDGE = "WELD-EDGE-012";

    static Authentication admin() {
        return new UsernamePasswordAuthenticationToken("kim", "x", List.of(new SimpleGrantedAuthority("ROLE_admin"),
                new SimpleGrantedAuthority("ROLE_operator"), new SimpleGrantedAuthority("ROLE_viewer")));
    }

    // ---- A-04: 콘솔 사용자 ----

    @Test
    void devInstallKeepsPlaintextDevAccounts() {
        List<UserDetails> u = SecurityConfig.parseUsers(List.of("admin:admin:admin", "operator:operator:operator", "viewer:viewer:viewer"), true);
        assertEquals(3, u.size());
        assertEquals("{noop}admin", u.get(0).getPassword());
        assertEquals(3, u.get(0).getAuthorities().size());
        assertEquals(1, u.get(2).getAuthorities().size());
    }

    @Test
    void prodInstallRefusesPlaintextAndDevPasswordsEvenWhenHashed() {
        BCryptPasswordEncoder b = new BCryptPasswordEncoder(4);
        // 평문
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> SecurityConfig.parseUsers(List.of("admin:admin:admin"), false));
        assertTrue(e.getMessage().contains("평문"), e.getMessage());
        assertThrows(IllegalStateException.class, () -> SecurityConfig.parseUsers(List.of("kim:Long-Enough-Secret-1:admin"), false));
        assertThrows(IllegalStateException.class, () -> SecurityConfig.parseUsers(List.of("kim:{noop}Long-Enough-Secret-1:admin"), false));
        // 해시지만 개발 계정 비밀번호(admin, 이름과 같은 값)
        assertThrows(IllegalStateException.class, () -> SecurityConfig.parseUsers(List.of("siteadmin:{bcrypt}" + b.encode("admin") + ":admin"), false));
        assertThrows(IllegalStateException.class, () -> SecurityConfig.parseUsers(List.of("kim:{bcrypt}" + b.encode("kim") + ":operator"), false));
        // 사용자가 없으면 뜨지 않는다
        assertThrows(IllegalStateException.class, () -> SecurityConfig.parseUsers(List.of(), false));
        // 정상: 해시 + 다른 비밀번호
        String hash = "{bcrypt}" + b.encode("Long-Enough-Secret-1");
        List<UserDetails> u = SecurityConfig.parseUsers(List.of("kim:" + hash + ":operator"), false);
        assertEquals(hash, u.get(0).getPassword());
        assertEquals(2, u.get(0).getAuthorities().size());
        assertThrows(IllegalArgumentException.class, () -> SecurityConfig.parseUsers(List.of("kim:" + hash + ":root"), false));
    }

    // ---- B-17: ext 소스 ----

    static ExtController ext(Db db, EmqxClient emqx) {
        BrokerService broker = mock(BrokerService.class);
        when(broker.acl()).thenReturn("{deny, all}.");
        return new ExtController(EnrollPackAndDriverTest.props(java.nio.file.Path.of("ca"), java.nio.file.Path.of("s")), db, emqx, broker, mock(BridgeClient.class));
    }

    static Map<String, Object> source(boolean enabled) {
        return new HashMap<>(Map.of("name", "lora01", "username", "ext-lora01", "virtualEdge", "EXT-LORA01-01", "deviceId", "DEV-01",
                "enabled", enabled, "mapping", "[]", "createdAt", 1L));
    }

    @Test
    void extUpdateValidatesPasswordBeforeTouchingDbOrBroker() {
        Db db = mock(Db.class);
        EmqxClient emqx = mock(EmqxClient.class);
        when(db.row(startsWith("select * from ext_source"), any())).thenReturn(source(true));
        ExtController c = ext(db, emqx);
        assertThrows(IllegalArgumentException.class,
                () -> c.update("lora01", new ExtController.SourceBody(null, "short", "DEV-09", false, null), admin()));
        verify(db, never()).update(anyString(), any(Object[].class));
        verifyNoInteractions(emqx);
    }

    @Test
    void extStopDisablesAccountKicksSessionsThenReappliesAcl() throws Exception {
        Db db = mock(Db.class);
        EmqxClient emqx = mock(EmqxClient.class);
        when(db.row(startsWith("select * from ext_source"), any())).thenReturn(source(true));
        when(emqx.get(startsWith("/clients?username="), eq("ext-lora01")))
                .thenReturn(Json.MAPPER.readTree("{\"data\":[{\"clientid\":\"gw-1\"},{\"clientid\":\"gw-2\"}]}"));
        ExtController c = ext(db, emqx);
        c.update("lora01", new ExtController.SourceBody(null, null, null, false, null), admin());
        InOrder o = inOrder(db, emqx);
        o.verify(db).update(startsWith("update ext_source set"), eq("DEV-01"), eq(false), eq("[]"), eq("lora01"));
        o.verify(emqx).post(eq("/banned"), argThat((Map<String, Object> m) -> "username".equals(m.get("as")) && "ext-lora01".equals(m.get("who"))));
        o.verify(emqx).delete("/clients/{id}", "gw-1");
        o.verify(emqx).delete("/clients/{id}", "gw-2");
        o.verify(emqx).put(eq("/authorization/sources/file"), any());
    }

    @Test
    void extResumeLiftsTheAccountBan() {
        Db db = mock(Db.class);
        EmqxClient emqx = mock(EmqxClient.class);
        when(db.row(startsWith("select * from ext_source"), any())).thenReturn(source(false));
        ExtController c = ext(db, emqx);
        c.update("lora01", new ExtController.SourceBody(null, null, null, true, null), admin());
        verify(emqx).delete("/banned/{as}/{who}", "username", "ext-lora01");
        verify(emqx, never()).post(eq("/banned"), any());
        verify(emqx).put(eq("/authorization/sources/file"), any());
    }

    @Test
    void extUpdateWithoutEnabledChangeDoesNotTouchBanOrAcl() {
        Db db = mock(Db.class);
        EmqxClient emqx = mock(EmqxClient.class);
        when(db.row(startsWith("select * from ext_source"), any())).thenReturn(source(true));
        ExtController c = ext(db, emqx);
        c.update("lora01", new ExtController.SourceBody(null, "new-password-1", null, null, null), admin());
        verify(emqx).put(eq("/authentication/{id}/users/{u}"), any(), eq(ExtController.AUTHN), eq("ext-lora01"));
        verifyNoMoreInteractions(emqx);
    }

    // ---- B-18: 구성요소 버전 ----

    @Test
    void componentVersionComesFromBuildInfo() {
        assertEquals("2.0.0", Components.versionOf("{\"build\":{\"artifact\":\"bridge\",\"version\":\"2.0.0\",\"group\":\"com.myiot\"}}"));
        assertNull(Components.versionOf("{}"));          // 빌드 정보가 없는 옛 이미지
        assertNull(Components.versionOf("not json"));
        assertEquals("http://est-proxy:8080/actuator/info", Components.infoUrl("http://est-proxy:8080/actuator/health"));
        assertEquals("http://x:8082/actuator/info", Components.infoUrl("http://x:8082/actuator/health/readiness"));
        assertNull(Components.infoUrl("http://registry:5000/v2/"));
    }

    // ---- B-19: 중복 등록 409 ----

    @Test
    void duplicateEdgeRegistrationIsConflict() {
        Db db = mock(Db.class);
        when(db.row(startsWith("select 1 from edge where"), any())).thenReturn(new HashMap<>(Map.of("x", 1)));
        EdgeService svc = new EdgeService(EnrollPackAndDriverTest.props(java.nio.file.Path.of("ca"), java.nio.file.Path.of("s")), db,
                mock(BridgeClient.class), mock(Revocation.class), mock(DriverService.class));
        ApiErrors.Conflict e = assertThrows(ApiErrors.Conflict.class, () -> svc.register(EDGE, "ring-25", "용접", null, "kim"));
        assertEquals(409, new ApiErrors().conflict(e).getStatusCode().value());
        verify(db, never()).update(startsWith("insert into edge"), any(Object[].class));
        // 형식 오류는 그대로 400 (IllegalArgumentException)
        assertThrows(IllegalArgumentException.class, () -> svc.register("bad id", "ring-25", null, null, "kim"));
    }

    // ---- B-20: 감사 기록 ----

    @Test
    void importCsvIsAuditedButValidateIsNot() {
        AuditService audit = new AuditService(mock(Db.class));
        HttpServletRequest validate = mock(HttpServletRequest.class);
        when(validate.getRequestURI()).thenReturn("/api/edges/" + EDGE + "/config/validate");
        when(validate.getMethod()).thenReturn("POST");
        assertTrue(audit.shouldNotFilter(validate));
        HttpServletRequest csv = mock(HttpServletRequest.class);
        when(csv.getRequestURI()).thenReturn("/api/edges/" + EDGE + "/config/import-csv");
        when(csv.getMethod()).thenReturn("POST");
        assertFalse(audit.shouldNotFilter(csv));
    }

    @Test
    void logoutIsAuditedWithTheSessionUser() {
        AuditService audit = mock(AuditService.class);
        AuthController c = new AuthController(mock(AuthenticationManager.class), mock(SecurityContextRepository.class), audit);
        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpSession session = mock(HttpSession.class);
        when(req.getSession(false)).thenReturn(session);
        when(session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY)).thenReturn(new SecurityContextImpl(admin()));
        assertEquals(Map.of("ok", true), c.logout(req));
        InOrder o = inOrder(audit, session);
        o.verify(audit).record("kim", "admin", "LOGOUT", null, null, true);
        o.verify(session).invalidate();
        // 로그인하지 않은 호출은 남기지 않는다
        AuditService audit2 = mock(AuditService.class);
        HttpServletRequest anon = mock(HttpServletRequest.class);
        new AuthController(mock(AuthenticationManager.class), mock(SecurityContextRepository.class), audit2).logout(anon);
        verifyNoInteractions(audit2);
    }
}
