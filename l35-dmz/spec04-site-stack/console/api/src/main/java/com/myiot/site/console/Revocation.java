package com.myiot.site.console;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

/**
 * 인증서 폐기와 브로커 반영 (B04 콘솔, B14 (6) 폐기 반영 — 개발 대체).
 * <p>
 * 운영 목표는 PKI 폐기 + 브로커의 CRL/OCSP 확인이다. 오픈소스 EMQX 개발 환경에는 그것이 없으므로 폐기 즉시
 * ① EMQX REST로 세션을 내보내고(DELETE /clients/edge-{E}) ② banned 에 clientid {@code edge-{E}}와 username {@code {E}}
 * (인증서 CN = peer_cert_as_username)를 올려 재접속을 막는다.
 * 같은 ID로 토큰 등록(재발급 → simpleenroll)이 끝나 새 인증서가 발급되면 {@link #sweep()}이 ban을 푼다. 갱신(simplereenroll)으로는
 * 풀리지 않고, C20이 금지 중인 엣지의 갱신을 403(BANNED)으로 거부한다 (점검 A-03). ban은 인증서가 아니라 ID 단위라서,
 * 그 뒤로는 폐기된 옛 인증서도 만료 전까지 다시 붙을 수 있다 — CRL/OCSP가 붙기 전까지의 한계 (README 8장).
 */
@Service
public class Revocation {
    private static final Logger log = LoggerFactory.getLogger(Revocation.class);

    private final Db db;
    private final EmqxClient emqx;

    public Revocation(Db db, EmqxClient emqx) {
        this.db = db;
        this.emqx = emqx;
    }

    /** 일련번호 하나를 폐기한다. 이미 폐기됐으면 false. 브로커 반영은 하지 않는다 ({@link #ban} 따로). */
    public boolean revokeSerial(String serial, String reason, String actor) {
        Map<String, Object> c = db.row("select edge_node_id, not_after from cert where serial = ?", serial);
        if (c == null) return false;
        long now = System.currentTimeMillis();
        if (db.update("update cert set revoked_at = ?, revoke_reason = ? where serial = ? and revoked_at is null", now, reason, serial) != 1) return false;
        db.update("insert into cert_event(ts, edge_node_id, action, result, http_status, reason, serial, not_after) values (?,?,'revoke','OK',null,?,?,?)",
                now, c.get("edgeNodeId"), "revoked by " + actor + ": " + reason, serial, c.get("notAfter"));
        return true;
    }

    /** 엣지의 폐기되지 않은 인증서를 모두 폐기한다(만료된 것 포함). 폐기한 일련번호 목록. */
    public List<String> revokeAllCerts(String edge, String reason, String actor) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> r : db.rows("select serial from cert where edge_node_id = ? and revoked_at is null order by not_before", edge)) {
            String s = (String) r.get("serial");
            if (revokeSerial(s, reason, actor)) out.add(s);
        }
        return out;
    }

    /** 엣지 단위 폐기: 인증서 전부 폐기 + 세션 종료 + banned. {revoked: [...], banned, kicked}. */
    public Map<String, Object> revokeEdge(String edge, String reason, String actor) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("edgeNodeId", edge);
        m.put("revoked", revokeAllCerts(edge, reason, actor));
        // 아직 쓰지 않은 등록 토큰도 무효로 한다. 남겨 두면 그 토큰으로 다시 발급받고 접속 금지도 자동으로 풀린다 (매뉴얼 작성 중 찾은 결함).
        // 재발급(reissue)은 이 뒤에 새 토큰을 낸다.
        m.put("tokensRevoked", db.update("update enroll_token set revoked_at = ? where edge_node_id = ? and used_at is null and revoked_at is null",
                System.currentTimeMillis(), edge));
        m.putAll(ban(edge, reason, actor));
        return m;
    }

    /** 세션 강제 종료 + banned 등록. 브로커가 응답하지 않아도 DB 표시는 남기고(다음 sweep에서 다시 시도하지는 않는다) 결과를 돌려준다. */
    public Map<String, Object> ban(String edge, String reason, String actor) {
        Map<String, Object> m = new LinkedHashMap<>();
        long now = System.currentTimeMillis();
        db.update("insert into edge_ban(edge_node_id, banned_at, banned_by, reason) values (?,?,?,?) "
                + "on conflict (edge_node_id) do update set banned_at = excluded.banned_at, banned_by = excluded.banned_by, reason = excluded.reason",
                edge, now, actor, reason);
        m.put("banned", banEntry("clientid", "edge-" + edge, reason) & banEntry("username", edge, reason));
        m.put("kicked", kick(edge));
        return m;
    }

    private boolean banEntry(String as, String who, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("as", as);
        body.put("who", who);
        body.put("by", "site-console");
        body.put("reason", "certificate revoked: " + (reason == null ? "" : reason));
        try {
            emqx.post("/banned", body);
            return true;
        } catch (HttpClientErrorException e) {
            // 이미 등록돼 있으면 400 ALREADY_EXISTS. 그대로 막혀 있으므로 성공으로 본다
            if (e.getStatusCode().value() == 400 && e.getResponseBodyAsString().contains("ALREADY")) return true;
            log.warn("EMQX banned 등록 실패 {}={}: {}", as, who, e.getMessage());
            return false;
        } catch (RuntimeException e) {
            log.warn("EMQX banned 등록 실패 {}={}: {}", as, who, e.toString());
            return false;
        }
    }

    private boolean kick(String edge) {
        try {
            emqx.delete("/clients/{id}", "edge-" + edge);
            return true;
        } catch (RuntimeException e) {
            return false; // 접속 중이 아니면 끊을 것이 없다
        }
    }

    /** ban을 풀고 표시를 지운다. */
    public boolean unban(String edge) {
        boolean ok = true;
        for (String[] k : new String[][]{{"clientid", "edge-" + edge}, {"username", edge}}) {
            try {
                emqx.delete("/banned/{as}/{who}", k[0], k[1]);
            } catch (HttpClientErrorException.NotFound e) {
                // 이미 없다
            } catch (RuntimeException e) {
                log.warn("EMQX banned 해제 실패 {}={}: {}", k[0], k[1], e.toString());
                ok = false;
            }
        }
        if (ok) db.update("delete from edge_ban where edge_node_id = ?", edge);
        return ok;
    }

    public boolean isBanned(String edge) {
        return db.row("select 1 from edge_ban where edge_node_id = ?", edge) != null;
    }

    /**
     * 해제 조건 (점검 A-03, AUDIT §5.2): ban 뒤에 그 엣지에 <b>토큰 등록(simpleenroll, cert_event.action = 'enroll')</b>으로 발급된
     * 인증서가 있고 그 인증서가 폐기되지 않았을 때만 푼다. 갱신(reenroll) 발급은 해제 조건이 아니다 — C20도 금지 중인 엣지의 갱신을 403으로 거부한다.
     */
    static final String SWEEP_SQL = "select b.edge_node_id from edge_ban b where exists (select 1 from cert_event ev join cert c on c.serial = ev.serial "
            + "where ev.edge_node_id = b.edge_node_id and ev.action = 'enroll' and ev.result = 'OK' and ev.ts >= b.banned_at "
            + "and c.issued_via = 'enroll' and c.revoked_at is null)";

    /** ban 뒤에 재발급 꾸러미의 토큰으로 새 인증서가 발급됐으면 ban을 푼다 (재발급 → 등록 완료). */
    @Scheduled(fixedDelayString = "${console.unban-interval-ms:3000}", initialDelay = 10000)
    public void sweep() {
        try {
            for (Map<String, Object> b : db.rows(SWEEP_SQL)) {
                String edge = (String) b.get("edgeNodeId");
                if (unban(edge)) log.info("새 인증서 발급 확인 — {} 의 브로커 접속 금지를 풀었다", edge);
            }
        } catch (RuntimeException e) {
            log.debug("unban sweep skipped: {}", e.toString());
        }
    }
}
