package com.myiot.kafkaconsole.monitor;

import com.myiot.kafkaconsole.config.ConsoleProperties;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 관리자 계정 사용 감지 (스펙 05 §5.2 "꺼내 쓰면 기록하고 사용이 감지되면 경보", §6.4 관리자 계정 사용 1회 이상).
 * 브로커가 남기는 감사 로그 파일(관리자 주체의 줄만 있음)을 10초마다 이어 읽는다.
 * 콘솔이 관리자 인증서를 연 구간에 콘솔의 주소에서 온 요청은 콘솔 자신의 감사된 동작이므로 빼고, 나머지를 "콘솔 밖 사용"으로 기록한다.
 * <p>감지하지 못하는 것: 감사 로그 디렉터리가 연결되지 않은 설치, 콘솔이 관리자 인증서를 연 바로 그 구간에 콘솔과 같은 주소에서 한 사용,
 * 브로커 로그를 지우거나 로그 설정을 바꾼 경우.
 */
@Service
public class AdminUseDetector {
    private static final Logger log = LoggerFactory.getLogger(AdminUseDetector.class);
    static final String FILE_NAME = "iiot-admin-use.log";
    static final long SLACK_MS = 3_000;
    /** 한 번에 읽는 양의 상한. */
    private static final int MAX_BYTES = 4 * 1024 * 1024;

    private final ConsoleProperties props;
    private final JdbcTemplate jdbc;
    private final Map<Path, Long> offsets = new HashMap<>();
    private final Set<String> hosts = new TreeSet<>();
    private volatile Long skipBefore;
    private volatile long scannedAt;
    private volatile String status = "꺼짐 (admin-audit-dir 미설정)";

    public AdminUseDetector(ConsoleProperties props, JdbcTemplate jdbc) {
        this.props = props;
        this.jdbc = jdbc;
    }

    public boolean enabled() {
        return props.adminAuditDir() != null && !props.adminAuditDir().isBlank();
    }

    private Set<String> consoleHosts() {
        if (hosts.isEmpty()) {
            try {
                for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    for (InetAddress a : Collections.list(ni.getInetAddresses())) hosts.add(a.getHostAddress());
                }
            } catch (Exception e) {
                // 주소를 모르면 모든 사용을 콘솔 밖 사용으로 본다
            }
        }
        return hosts;
    }

    @Scheduled(fixedDelay = 10_000, initialDelay = 12_000)
    public synchronized void scan() {
        if (!enabled()) return;
        Path dir = Path.of(props.adminAuditDir());
        if (!Files.isDirectory(dir)) {
            status = "감사 로그 디렉터리가 없습니다: " + dir;
            return;
        }
        try {
            if (skipBefore == null) {
                // 콘솔을 다시 띄웠을 때 이미 기록한 줄을 또 세지 않는다
                Timestamp t = jdbc.queryForObject("select max(last_at) from admin_use_event", Timestamp.class);
                skipBefore = t == null ? 0L : t.getTime();
            }
            List<Path> files;
            try (Stream<Path> s = Files.walk(dir, 3)) {
                files = s.filter(p -> p.getFileName().toString().equals(FILE_NAME)).toList();
            }
            long now = System.currentTimeMillis();
            List<AdminUseLog.Session> sessions = new ArrayList<>();
            for (Map<String, Object> r : jdbc.queryForList("select started_at, ended_at from admin_session where started_at > now() - interval '2 hours'")) {
                Timestamp e = (Timestamp) r.get("ended_at");
                sessions.add(new AdminUseLog.Session(((Timestamp) r.get("started_at")).getTime(), e == null ? null : e.getTime()));
            }
            int external = 0, own = 0;
            for (Path f : files) {
                for (String line : readNew(f)) {
                    AdminUseLog.Line l = AdminUseLog.parse(line);
                    if (l == null || !l.principal().equals(props.adminPrincipal()) || l.ts() <= skipBefore) continue;
                    if (AdminUseLog.ownAudited(l, consoleHosts(), sessions, now, SLACK_MS)) {
                        own++;
                        continue;
                    }
                    external++;
                    Timestamp ts = new Timestamp(l.ts()), minute = new Timestamp(l.ts() / 60_000 * 60_000);
                    jdbc.update("insert into admin_use_event(minute, host, request, hits, first_at, last_at, sample) values (?,?,?,1,?,?,?) "
                                    + "on conflict (minute, host, request) do update set hits = admin_use_event.hits + 1, "
                                    + "last_at = greatest(admin_use_event.last_at, excluded.last_at)",
                            minute, l.host(), l.request(), ts, ts, l.operation() + " " + l.resource() + (l.allowed() ? "" : " (거부됨)"));
                }
            }
            if (external > 0) log.warn("관리자 계정({})이 콘솔 밖에서 쓰였습니다: {}건", props.adminPrincipal(), external);
            scannedAt = now;
            status = "감시 중 (파일 " + files.size() + "개" + (own > 0 ? ", 이번 주기 콘솔 자신의 동작 " + own + "줄 제외" : "") + ")";
        } catch (Exception e) {
            status = "감사 로그를 읽지 못했습니다: " + e;
            log.debug("admin use scan failed: {}", e.toString());
        }
    }

    /** 지난번에 읽은 곳부터 끝까지의 완성된 줄. 파일이 줄어들었으면(교체) 처음부터 읽는다. */
    private List<String> readNew(Path f) throws Exception {
        List<String> out = new ArrayList<>();
        try (RandomAccessFile raf = new RandomAccessFile(f.toFile(), "r")) {
            long len = raf.length(), from = offsets.getOrDefault(f, 0L);
            if (from > len) from = 0;
            int n = (int) Math.min(len - from, MAX_BYTES);
            if (n <= 0) return out;
            byte[] buf = new byte[n];
            raf.seek(from);
            raf.readFully(buf);
            int lastNl = -1;
            for (int i = n - 1; i >= 0; i--) {
                if (buf[i] == '\n') {
                    lastNl = i;
                    break;
                }
            }
            if (lastNl < 0) return out;
            for (String line : new String(buf, 0, lastNl, StandardCharsets.UTF_8).split("\n")) out.add(line);
            offsets.put(f, from + lastNl + 1);
        }
        return out;
    }

    /** 최근 holdHours 시간 안의 콘솔 밖 사용 (경보 조건). */
    public Map<String, Object> recent() {
        Map<String, Object> m = jdbc.queryForMap("select coalesce(sum(hits), 0) as hits, max(last_at) as last_at, "
                + "string_agg(distinct host, ', ') as hosts, string_agg(distinct request, ', ') as requests from admin_use_event "
                + "where last_at > now() - make_interval(hours => ?)", props.adminUseHoldHours());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hits", ((Number) m.get("hits")).longValue());
        out.put("lastAt", m.get("last_at") instanceof Timestamp t ? t.getTime() : null);
        out.put("hosts", m.get("hosts"));
        out.put("requests", m.get("requests"));
        return out;
    }

    /** 화면용: 감지 상태, 콘솔 밖 사용 목록, 콘솔이 관리자 인증서를 연 기록. */
    public Map<String, Object> view() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled());
        out.put("status", status);
        out.put("scannedAt", scannedAt);
        out.put("principal", props.adminPrincipal());
        out.put("holdHours", props.adminUseHoldHours());
        out.put("recent", recent());
        out.put("externalUse", jdbc.queryForList("select minute, host, request, hits, first_at, last_at, sample from admin_use_event order by last_at desc limit 100"));
        out.put("consoleSessions", jdbc.queryForList("select id, actor, role, operation, target, reason, started_at, ended_at, result from admin_session order by id desc limit 100"));
        return out;
    }
}
