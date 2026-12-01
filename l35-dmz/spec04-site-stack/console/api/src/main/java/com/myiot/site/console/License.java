package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 브로커 버전·라이선스와 경보 조건 (스펙 04 §4.3: 라이선스 만료 30일 전부터, 접속 수가 라이선스 한도의 80% 초과).
 * 값의 출처: EMQX Enterprise의 GET /license. 개발의 오픈소스 EMQX에는 라이선스가 없으므로 "오픈소스 (라이선스 없음)"으로 보여 주고,
 * site.yaml의 broker.licenseOverride.{expiresAt,maxConnections}가 있으면 그 값으로 경보 규칙만 돌린다 (개발용 대체값).
 */
public record License(String version, String edition, String editionLabel, boolean licensed, String source, String customer,
                      Long expiryAt, Long daysLeft, Long maxConnections, long connections, Double usagePct,
                      boolean expiryAlarm, boolean connectionAlarm) {
    public static final long DAY = 86_400_000L;
    public static final int EXPIRY_WARN_DAYS = 30;
    public static final int CONNECTION_WARN_PCT = 80;
    public static final String OPEN_SOURCE_LABEL = "오픈소스 (라이선스 없음)";

    /** 만료 30일 전부터 (이미 지난 것 포함). */
    public static boolean expiryAlarm(Long expiryAt, long now) {
        return expiryAt != null && expiryAt - now <= EXPIRY_WARN_DAYS * DAY;
    }

    /** 한도의 80%를 넘으면 (정확히 80%는 아니다). 한도가 없으면 경보도 없다. */
    public static boolean connectionAlarm(long connections, Long max) {
        return max != null && max > 0 && connections * 100 > max * CONNECTION_WARN_PCT;
    }

    /**
     * @param emqxLicense GET /license 응답 (오픈소스는 404 → null)
     * @param overrideExpiresAt·overrideMax site.yaml의 개발용 대체값. 실제 라이선스가 있으면 쓰지 않는다
     */
    public static License of(String version, String edition, JsonNode emqxLicense, String overrideExpiresAt, String overrideMax,
                             long connections, long now) {
        boolean licensed = emqxLicense != null && emqxLicense.hasNonNull("expiry_at");
        Long expiry;
        Long max;
        String source;
        String customer = null;
        if (licensed) {
            expiry = parseDate(emqxLicense.path("expiry_at").asText());
            max = emqxLicense.path("max_connections").canConvertToLong() ? emqxLicense.path("max_connections").asLong() : null;
            customer = emqxLicense.path("customer").asText(null);
            source = "emqx";
        } else {
            expiry = parseDate(overrideExpiresAt);
            max = overrideMax != null && overrideMax.matches("\\d{1,15}") ? Long.valueOf(overrideMax) : null;
            source = expiry != null || max != null ? "site.yaml (개발용 대체값)" : null;
        }
        String label = licensed ? "EMQX " + (edition == null ? "Enterprise" : edition)
                : edition != null && !edition.toLowerCase().startsWith("open") ? edition + " (라이선스 정보를 읽지 못함)" : OPEN_SOURCE_LABEL;
        Long days = expiry == null ? null : Math.floorDiv(expiry - now, DAY);
        Double pct = max == null || max <= 0 ? null : Math.round(connections * 1000.0 / max) / 10.0;
        return new License(version, edition, label, licensed, source, customer, expiry, days, max, connections, pct,
                expiryAlarm(expiry, now), connectionAlarm(connections, max));
    }

    /** "2027-01-31" 또는 ISO 시각. 날짜만 있으면 그날의 끝(UTC)으로 본다. 읽을 수 없으면 null. */
    static Long parseDate(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return LocalDate.parse(s.trim()).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() - 1;
        } catch (RuntimeException e) {
            try {
                return OffsetDateTime.parse(s.trim()).toInstant().toEpochMilli();
            } catch (RuntimeException e2) {
                return null;
            }
        }
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", version);
        m.put("edition", edition);
        m.put("editionLabel", editionLabel);
        m.put("licensed", licensed);
        m.put("source", source);
        m.put("customer", customer);
        m.put("expiryAt", expiryAt);
        m.put("daysLeft", daysLeft);
        m.put("maxConnections", maxConnections);
        m.put("connections", connections);
        m.put("usagePct", usagePct);
        m.put("expiryAlarm", expiryAlarm);
        m.put("connectionAlarm", connectionAlarm);
        return m;
    }
}
