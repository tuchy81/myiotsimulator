package com.myiot.kafkaconsole.monitor;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 브로커 authorizer 감사 로그의 한 줄 (스펙 05 §5.2 관리자 계정 사용 감지).
 * 브로커는 kafka.authorizer.logger 를 DEBUG 로 두고, 관리자 주체의 줄만 걸러 파일에 남긴다 (install/compose/kafka/start-kafka.sh).
 * 형식: {@code 2026-12-01T03:04:05.678+0000 Principal = User:iiot-kafka-admin is Allowed operation = CREATE from host = 172.20.0.5
 * on resource = Topic:LITERAL:manual.test for request = CreateTopics with resourceRefCount = 1 based on rule SuperUser}
 */
public final class AdminUseLog {
    private static final Pattern LINE = Pattern.compile(
            "^(\\S+) Principal = User:(\\S+) is (Allowed|Denied) [oO]peration = (\\S+) from host = (\\S+) on resource = (\\S+) for request = (\\S+).*");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ");

    public record Line(long ts, String principal, boolean allowed, String operation, String host, String resource, String request) {}

    /** 콘솔이 관리자 인증서를 연 구간. endedAt 이 null 이면 아직 열려 있다. */
    public record Session(long startedAt, Long endedAt) {}

    private AdminUseLog() {}

    /** 형식이 다르면 null. */
    public static Line parse(String line) {
        if (line == null) return null;
        Matcher m = LINE.matcher(line.trim());
        if (!m.matches()) return null;
        try {
            long ts = OffsetDateTime.parse(m.group(1), TS).toInstant().toEpochMilli();
            return new Line(ts, m.group(2), "Allowed".equals(m.group(3)), m.group(4), m.group(5), m.group(6), m.group(7));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 콘솔 자신의 감사된 동작인지: 콘솔의 주소에서 왔고, 콘솔이 관리자 인증서를 연 구간(앞뒤 slackMs 여유) 안이어야 한다.
     * 둘 중 하나라도 아니면 콘솔 밖에서 관리자 계정을 쓴 것으로 본다.
     */
    public static boolean ownAudited(Line l, Collection<String> consoleHosts, Collection<Session> sessions, long nowMs, long slackMs) {
        if (!consoleHosts.contains(l.host())) return false;
        for (Session s : sessions) {
            long end = s.endedAt() == null ? nowMs : s.endedAt();
            if (l.ts() >= s.startedAt() - slackMs && l.ts() <= end + slackMs) return true;
        }
        return false;
    }
}
